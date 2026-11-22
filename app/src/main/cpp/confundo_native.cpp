#include <jni.h>
#include <android/log.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/system_properties.h>
#include <sys/utsname.h>
#include <unistd.h>
#include <vulkan/vulkan_core.h>

#include <atomic>
#include <cstdarg>
#include <cstring>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <unordered_map>
#include <vector>

#include "shadowhook.h"

#define LOG_TAG "ConfundoNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

std::unordered_map<std::string, std::string> g_props;
std::string g_cache_dir;           // 目标 App 可写缓存目录，用于生成改写后的文件并重定向
std::string g_kernel;              // 内核 release，用于 uname / /proc/version
std::string g_kernel_version;      // 内核编译版本，用于 uname.version / /proc/version
std::string g_vulkan_device_name;  // 与 GL_RENDERER 对齐的 Vulkan deviceName
long g_cpu_cores = 0;
long long g_cpu_max_freq_khz = 0;
long long g_mem_total_bytes = 0;
long long g_storage_total_bytes = 0;
long long g_storage_free_bytes = 0;
bool g_hide_vpn = false;
std::atomic<bool> g_installed{false};

thread_local bool tls_bypass = false;

const char* kMapsHideMarkers[] = {
        "libconfundo", "libshadowhook", "confundo_lib", "confundo_native",
        "shadowhook", "riru", "zygisk", "lsplant", "lsposed", "xposed", "edxp",
};

const std::string* LookupProp(const char* name) {
    if (name == nullptr) return nullptr;
    auto it = g_props.find(name);
    return it == g_props.end() ? nullptr : &it->second;
}

bool IsVpnInterface(const char* name) {
    if (name == nullptr) return false;
    return strncmp(name, "tun", 3) == 0 ||
           strncmp(name, "tap", 3) == 0 ||
           strncmp(name, "ppp", 3) == 0 ||
           strncmp(name, "wg", 2) == 0 ||
           strncmp(name, "ipsec", 5) == 0;
}

void CopyStr(char* dst, const std::string& src, size_t cap) {
    if (dst == nullptr || cap == 0) return;
    size_t n = src.size() < (cap - 1) ? src.size() : (cap - 1);
    memcpy(dst, src.c_str(), n);
    dst[n] = '\0';
}

std::string ReadRealFile(const char* path) {
    tls_bypass = true;
    std::ifstream in(path);
    std::stringstream ss;
    if (in) ss << in.rdbuf();
    tls_bypass = false;
    return ss.str();
}

// 把给定内容写入一次性临时文件并打开，随后立刻 unlink（fd 仍有效），返回只读 fd；失败返回 -1。
int MaterializeFd(const std::string& content) {
    if (g_cache_dir.empty()) return -1;
    std::string tmpl = g_cache_dir + "/redir.XXXXXX";
    std::vector<char> buf(tmpl.begin(), tmpl.end());
    buf.push_back('\0');
    tls_bypass = true;
    int fd = mkstemp(buf.data());
    if (fd >= 0) {
        const char* p = content.data();
        size_t left = content.size();
        while (left > 0) {
            ssize_t w = write(fd, p, left);
            if (w <= 0) break;
            p += w;
            left -= static_cast<size_t>(w);
        }
        lseek(fd, 0, SEEK_SET);
        unlink(buf.data());
    }
    tls_bypass = false;
    return fd;
}

std::string BuildSpoofedMeminfo() {
    std::string content = ReadRealFile("/proc/meminfo");
    if (content.empty() || g_mem_total_bytes <= 0) return {};
    std::stringstream in(content);
    std::stringstream out;
    std::string line;
    const std::string totalLine = "MemTotal:";
    bool replaced = false;
    while (std::getline(in, line)) {
        if (line.rfind(totalLine, 0) == 0) {
            out << "MemTotal:       " << (g_mem_total_bytes / 1024) << " kB\n";
            replaced = true;
        } else {
            out << line << '\n';
        }
    }
    return replaced ? out.str() : std::string();
}

std::string BuildSpoofedCpuinfo() {
    std::string content = ReadRealFile("/proc/cpuinfo");
    if (content.empty() || g_cpu_cores <= 0) return {};
    std::stringstream in(content);
    std::string preamble;
    std::vector<std::string> blocks;
    std::string line;
    std::string current;
    bool started = false;
    while (std::getline(in, line)) {
        std::string trimmed = line;
        size_t begin = trimmed.find_first_not_of(" \t");
        if (begin != std::string::npos) trimmed.erase(0, begin);
        if (trimmed.rfind("processor", 0) == 0) {
            if (started) blocks.push_back(current);
            current.clear();
            started = true;
        }
        if (started) {
            current += line;
            current += '\n';
        } else {
            preamble += line;
            preamble += '\n';
        }
    }
    if (started) blocks.push_back(current);
    if (blocks.empty()) return {};
    const size_t target = static_cast<size_t>(g_cpu_cores);
    std::stringstream out;
    out << preamble;
    for (size_t i = 0; i < target; ++i) {
        std::string block = i < blocks.size() ? blocks[i] : blocks.back();
        if (i >= blocks.size()) {
            size_t pos = block.find("processor");
            size_t colon = pos == std::string::npos ? std::string::npos : block.find(':', pos);
            if (colon != std::string::npos) {
                size_t eol = block.find('\n', colon);
                if (eol == std::string::npos) eol = block.size();
                block = block.substr(0, colon + 1) + " " + std::to_string(i) + block.substr(eol);
            }
        }
        out << block;
    }
    return out.str();
}

std::string BuildSpoofedMaxFreq() {
    if (g_cpu_max_freq_khz <= 0) return {};
    return std::to_string(g_cpu_max_freq_khz) + "\n";
}

bool IsDataPath(const char* path) {
    if (path == nullptr) return false;
    return strcmp(path, "/data") == 0 ||
           strncmp(path, "/data/", 6) == 0 ||
           strncmp(path, "/storage/emulated", 17) == 0 ||
           strcmp(path, "/sdcard") == 0 ||
           strncmp(path, "/sdcard/", 8) == 0;
}

// ---- __system_property_get ----------------------------------------------
using PropGetFn = int (*)(const char*, char*);
PropGetFn orig_property_get = nullptr;

int MyPropertyGet(const char* name, char* value) {
    SHADOWHOOK_STACK_SCOPE();  // SHARED 模式必需：清理 hub 栈状态，否则 proxy 仅生效一次后被判为递归而跳过。
    if (const std::string* spoof = LookupProp(name)) {
        size_t n = spoof->size();
        if (n > PROP_VALUE_MAX - 1) n = PROP_VALUE_MAX - 1;
        if (value != nullptr) {
            memcpy(value, spoof->c_str(), n);
            value[n] = '\0';
        }
        return static_cast<int>(n);
    }
    if (orig_property_get != nullptr) return orig_property_get(name, value);
    if (value != nullptr) value[0] = '\0';
    return 0;
}

// ---- __system_property_read --------
using PropReadFn = int (*)(const prop_info*, char*, char*);
PropReadFn orig_prop_read = nullptr;

int MyPropRead(const prop_info* pi, char* name, char* value) {
    SHADOWHOOK_STACK_SCOPE();
    // 常见用法是 find() + read(pi, nullptr, value)：调用方已知属性名，故传 name=nullptr。
    // 此时若不补一个自己的 name 缓冲区去回收属性名，就无法匹配 g_props，会漏出真实值。
    char name_buf[PROP_NAME_MAX];
    char* name_ptr = name != nullptr ? name : name_buf;
    if (name == nullptr) name_buf[0] = '\0';
    int r = orig_prop_read != nullptr ? orig_prop_read(pi, name_ptr, value) : -1;
    if (r >= 0) {
        if (const std::string* spoof = LookupProp(name_ptr)) {
            CopyStr(value, *spoof, PROP_VALUE_MAX);
            return static_cast<int>(spoof->size());
        }
    }
    return r;
}

// ---- __system_property_read_callback -------------------------------------
using PropReadCbFn = void (*)(const prop_info*,
                              void (*)(void*, const char*, const char*, uint32_t),
                              void*);
PropReadCbFn orig_prop_read_cb = nullptr;

struct ReadCbCtx {
    void (*callback)(void*, const char*, const char*, uint32_t);
    void* cookie;
};

void ReadCbTrampoline(void* cookie, const char* name, const char* value, uint32_t serial) {
    auto* ctx = static_cast<ReadCbCtx*>(cookie);
    const char* effective = value;
    if (const std::string* spoof = LookupProp(name)) effective = spoof->c_str();
    ctx->callback(ctx->cookie, name, effective, serial);
}

void MyPropReadCallback(const prop_info* pi,
                        void (*callback)(void*, const char*, const char*, uint32_t),
                        void* cookie) {
    SHADOWHOOK_STACK_SCOPE();
    if (orig_prop_read_cb == nullptr) return;
    ReadCbCtx ctx{callback, cookie};
    orig_prop_read_cb(pi, ReadCbTrampoline, &ctx);
}

// ---- uname（native 直读内核版本 / 主机名） --------------------------------
using UnameFn = int (*)(struct utsname*);
UnameFn orig_uname = nullptr;

int MyUname(struct utsname* buf) {
    SHADOWHOOK_STACK_SCOPE();
    int r = orig_uname != nullptr ? orig_uname(buf) : -1;
    if (r == 0 && buf != nullptr) {
        if (!g_kernel.empty()) CopyStr(buf->release, g_kernel, sizeof(buf->release));
        if (!g_kernel_version.empty()) CopyStr(buf->version, g_kernel_version, sizeof(buf->version));
        CopyStr(buf->nodename, "localhost", sizeof(buf->nodename));
    }
    return r;
}

// ---- openat（重定向 build.prop / /proc/version，过滤 /proc/self/maps） -----
using OpenatFn = int (*)(int, const char*, int, mode_t);
OpenatFn orig_openat = nullptr;
OpenatFn orig_openat64 = nullptr;

bool EndsWith(const char* s, const char* suffix) {
    size_t ls = strlen(s), lf = strlen(suffix);
    return ls >= lf && strcmp(s + (ls - lf), suffix) == 0;
}

bool IsSelfMaps(const char* path) {
    if (strcmp(path, "/proc/self/maps") == 0) return true;
    // /proc/<pid>/maps，其中 pid == 本进程
    char self[64];
    snprintf(self, sizeof(self), "/proc/%d/maps", getpid());
    return strcmp(path, self) == 0;
}

std::string BuildSpoofedProp(const char* path) {
    if (g_props.empty()) return {};
    std::string content = ReadRealFile(path);
    if (content.empty()) return {};
    std::stringstream in(content);
    std::stringstream out;
    std::string line;
    while (std::getline(in, line)) {
        size_t eq = line.find('=');
        if (eq != std::string::npos && eq > 0) {
            auto it = g_props.find(line.substr(0, eq));
            if (it != g_props.end()) {
                out << line.substr(0, eq) << '=' << it->second << '\n';
                continue;
            }
        }
        out << line << '\n';
    }
    return out.str();
}

std::string BuildSpoofedProcVersion() {
    if (g_kernel.empty() && g_kernel_version.empty()) return {};
    std::string content = ReadRealFile("/proc/version");
    if (content.empty()) return {};
    if (!g_kernel.empty()) {
        const std::string prefix = "Linux version ";
        size_t pos = content.find(prefix);
        if (pos != std::string::npos) {
            size_t start = pos + prefix.size();
            size_t end = content.find(' ', start);
            if (end != std::string::npos) {
                content = content.substr(0, start) + g_kernel + content.substr(end);
            }
        }
    }
    if (!g_kernel_version.empty()) {
        size_t close = content.rfind(')');
        if (close != std::string::npos) {
            size_t eol = content.find('\n', close);
            if (eol == std::string::npos) eol = content.size();
            content = content.substr(0, close + 1) + " " + g_kernel_version + content.substr(eol);
        }
    }
    return content;
}

std::string BuildFilteredMaps(const char* path) {
    std::string content = ReadRealFile(path);
    if (content.empty()) return {};
    std::stringstream in(content);
    std::stringstream out;
    std::string line;
    while (std::getline(in, line)) {
        bool hide = false;
        for (const char* marker : kMapsHideMarkers) {
            if (line.find(marker) != std::string::npos) {
                hide = true;
                break;
            }
        }
        if (!hide) out << line << '\n';
    }
    return out.str();
}

// /proc/net/{route,dev,ipv6_route,if_inet6} carry the interface name as one
// whitespace-separated column (dev appends ':'), so match whole tokens only.
bool LineNamesVpnInterface(const std::string& line) {
    std::stringstream tokens(line);
    std::string token;
    while (tokens >> token) {
        if (!token.empty() && token.back() == ':') token.pop_back();
        if (IsVpnInterface(token.c_str())) return true;
    }
    return false;
}

std::string BuildFilteredVpnProc(const char* path) {
    std::string content = ReadRealFile(path);
    if (content.empty()) return {};
    std::stringstream in(content);
    std::stringstream out;
    std::string line;
    while (std::getline(in, line)) {
        if (!LineNamesVpnInterface(line)) out << line << '\n';
    }
    return out.str();
}

bool IsVpnProcPath(const char* path) {
    const char* tail = nullptr;
    if (strncmp(path, "/proc/net/", 10) == 0) {
        tail = path + 10;
    } else if (strncmp(path, "/proc/self/net/", 15) == 0) {
        tail = path + 15;
    }
    if (tail == nullptr) return false;
    return strcmp(tail, "route") == 0 || strcmp(tail, "ipv6_route") == 0 ||
           strcmp(tail, "dev") == 0 || strcmp(tail, "if_inet6") == 0;
}

int HandleSpoofedPath(const char* pathname, int flags) {
    if (tls_bypass || pathname == nullptr) return -1;
    if ((flags & O_ACCMODE) != O_RDONLY || (flags & O_PATH) != 0) return -1;

    std::string content;
    if (EndsWith(pathname, "/build.prop") ||
        EndsWith(pathname, "/default.prop") ||
        EndsWith(pathname, "/prop.default")) {
        content = BuildSpoofedProp(pathname);
    } else if (strcmp(pathname, "/proc/version") == 0) {
        content = BuildSpoofedProcVersion();
    } else if (strcmp(pathname, "/proc/meminfo") == 0) {
        content = BuildSpoofedMeminfo();
    } else if (strcmp(pathname, "/proc/cpuinfo") == 0) {
        content = BuildSpoofedCpuinfo();
    } else if ((EndsWith(pathname, "/cpuinfo_max_freq") ||
                EndsWith(pathname, "/scaling_max_freq")) &&
               strstr(pathname, "/cpufreq/") != nullptr) {
        content = BuildSpoofedMaxFreq();
    } else if (IsSelfMaps(pathname)) {
        content = BuildFilteredMaps(pathname);
    } else if (g_hide_vpn && IsVpnProcPath(pathname)) {
        content = BuildFilteredVpnProc(pathname);
    }
    return content.empty() ? -1 : MaterializeFd(content);
}

using OpenFn = int (*)(const char*, int, ...);
OpenFn orig_open = nullptr;
OpenFn orig_open64 = nullptr;

int MyOpen(const char* pathname, int flags, ...) {
    SHADOWHOOK_STACK_SCOPE();
    mode_t mode = 0;
    if ((flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    int fd = HandleSpoofedPath(pathname, flags);
    if (fd >= 0) return fd;
    return orig_open != nullptr ? orig_open(pathname, flags, mode) : -1;
}

int MyOpen64(const char* pathname, int flags, ...) {
    SHADOWHOOK_STACK_SCOPE();
    mode_t mode = 0;
    if ((flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    int fd = HandleSpoofedPath(pathname, flags);
    if (fd >= 0) return fd;
    return orig_open64 != nullptr ? orig_open64(pathname, flags, mode) : -1;
}

int MyOpenat(int dirfd, const char* pathname, int flags, mode_t mode) {
    SHADOWHOOK_STACK_SCOPE();
    int fd = HandleSpoofedPath(pathname, flags);
    if (fd >= 0) return fd;
    return orig_openat != nullptr ? orig_openat(dirfd, pathname, flags, mode) : -1;
}

int MyOpenat64(int dirfd, const char* pathname, int flags, mode_t mode) {
    SHADOWHOOK_STACK_SCOPE();
    int fd = HandleSpoofedPath(pathname, flags);
    if (fd >= 0) return fd;
    return orig_openat64 != nullptr ? orig_openat64(dirfd, pathname, flags, mode) : -1;
}

// ---- sysconf / statvfs / statfs -----------------------------------------
using SysconfFn = long (*)(int);
SysconfFn orig_sysconf = nullptr;

long MySysconf(int name) {
    SHADOWHOOK_STACK_SCOPE();
    if (g_cpu_cores > 0 &&
        (name == _SC_NPROCESSORS_CONF || name == _SC_NPROCESSORS_ONLN)) {
        return g_cpu_cores;
    }
    return orig_sysconf != nullptr ? orig_sysconf(name) : -1;
}

using StatvfsFn = int (*)(const char*, struct statvfs*);
StatvfsFn orig_statvfs = nullptr;

int MyStatvfs(const char* path, struct statvfs* buf) {
    SHADOWHOOK_STACK_SCOPE();
    int r = orig_statvfs != nullptr ? orig_statvfs(path, buf) : -1;
    if (r == 0 && buf != nullptr && g_storage_total_bytes > 0 && IsDataPath(path)) {
        unsigned long frsize = buf->f_frsize != 0 ? buf->f_frsize : 4096UL;
        buf->f_blocks = static_cast<unsigned long>(g_storage_total_bytes / frsize);
        buf->f_bfree = static_cast<unsigned long>(g_storage_free_bytes / frsize);
        buf->f_bavail = static_cast<unsigned long>(g_storage_free_bytes / frsize);
    }
    return r;
}

using StatfsFn = int (*)(const char*, struct statfs*);
StatfsFn orig_statfs = nullptr;

int MyStatfs(const char* path, struct statfs* buf) {
    SHADOWHOOK_STACK_SCOPE();
    int r = orig_statfs != nullptr ? orig_statfs(path, buf) : -1;
    if (r == 0 && buf != nullptr && g_storage_total_bytes > 0 && IsDataPath(path)) {
        unsigned long bsize = buf->f_bsize != 0 ? buf->f_bsize : 4096UL;
        buf->f_blocks = static_cast<unsigned long>(g_storage_total_bytes / bsize);
        buf->f_bfree = static_cast<unsigned long>(g_storage_free_bytes / bsize);
        buf->f_bavail = static_cast<unsigned long>(g_storage_free_bytes / bsize);
    }
    return r;
}

// ---- native network-interface enumeration -------------------------------
using GetifaddrsFn = int (*)(struct ifaddrs**);
GetifaddrsFn orig_getifaddrs = nullptr;

int MyGetifaddrs(struct ifaddrs** ifap) {
    SHADOWHOOK_STACK_SCOPE();
    int result = orig_getifaddrs != nullptr ? orig_getifaddrs(ifap) : -1;
    if (result != 0 || !g_hide_vpn || ifap == nullptr) return result;

    // bionic frees the list node by node, so a detached node with a null
    // ifa_next can be released on its own through freeifaddrs().
    struct ifaddrs** link = ifap;
    while (*link != nullptr) {
        struct ifaddrs* item = *link;
        if (IsVpnInterface(item->ifa_name)) {
            *link = item->ifa_next;
            item->ifa_next = nullptr;
            freeifaddrs(item);
        } else {
            link = &item->ifa_next;
        }
    }
    return result;
}

using IfNameToIndexFn = unsigned int (*)(const char*);
IfNameToIndexFn orig_if_nametoindex = nullptr;

unsigned int MyIfNameToIndex(const char* name) {
    SHADOWHOOK_STACK_SCOPE();
    if (g_hide_vpn && IsVpnInterface(name)) return 0;
    return orig_if_nametoindex != nullptr ? orig_if_nametoindex(name) : 0;
}

// ---- Vulkan deviceName ----------------------------------------------------
using VkGetPropsFn = void (*)(VkPhysicalDevice, VkPhysicalDeviceProperties*);
VkGetPropsFn orig_vk_get_props = nullptr;

void OverwriteVkName(char* device_name) {
    if (device_name == nullptr || g_vulkan_device_name.empty()) return;
    CopyStr(device_name, g_vulkan_device_name, VK_MAX_PHYSICAL_DEVICE_NAME_SIZE);
}

void MyVkGetProps(VkPhysicalDevice device, VkPhysicalDeviceProperties* props) {
    SHADOWHOOK_STACK_SCOPE();
    if (orig_vk_get_props != nullptr) orig_vk_get_props(device, props);
    if (props != nullptr) OverwriteVkName(props->deviceName);
}

using VkGetProps2Fn = void (*)(VkPhysicalDevice, VkPhysicalDeviceProperties2*);
VkGetProps2Fn orig_vk_get_props2 = nullptr;

void MyVkGetProps2(VkPhysicalDevice device, VkPhysicalDeviceProperties2* props) {
    SHADOWHOOK_STACK_SCOPE();
    if (orig_vk_get_props2 != nullptr) orig_vk_get_props2(device, props);
    if (props != nullptr) OverwriteVkName(props->properties.deviceName);
}

void HookSym(const char* lib, const char* sym, void* proxy, void** orig) {
    void* stub = shadowhook_hook_sym_name(lib, sym, proxy, orig);
    if (stub == nullptr) {
        LOGW("hook failed: %s!%s (errno=%d)", lib, sym, shadowhook_get_errno());
    }
}

void InstallHooks() {
    HookSym("libc.so", "__system_property_get",
            reinterpret_cast<void*>(MyPropertyGet),
            reinterpret_cast<void**>(&orig_property_get));
    HookSym("libc.so", "__system_property_read",
            reinterpret_cast<void*>(MyPropRead),
            reinterpret_cast<void**>(&orig_prop_read));
    HookSym("libc.so", "__system_property_read_callback",
            reinterpret_cast<void*>(MyPropReadCallback),
            reinterpret_cast<void**>(&orig_prop_read_cb));
    HookSym("libc.so", "uname",
            reinterpret_cast<void*>(MyUname),
            reinterpret_cast<void**>(&orig_uname));
    HookSym("libc.so", "open",
            reinterpret_cast<void*>(MyOpen),
            reinterpret_cast<void**>(&orig_open));
    HookSym("libc.so", "open64",
            reinterpret_cast<void*>(MyOpen64),
            reinterpret_cast<void**>(&orig_open64));
    HookSym("libc.so", "openat",
            reinterpret_cast<void*>(MyOpenat),
            reinterpret_cast<void**>(&orig_openat));
    HookSym("libc.so", "openat64",
            reinterpret_cast<void*>(MyOpenat64),
            reinterpret_cast<void**>(&orig_openat64));
    HookSym("libc.so", "sysconf",
            reinterpret_cast<void*>(MySysconf),
            reinterpret_cast<void**>(&orig_sysconf));
    HookSym("libc.so", "statvfs",
            reinterpret_cast<void*>(MyStatvfs),
            reinterpret_cast<void**>(&orig_statvfs));
    HookSym("libc.so", "statfs",
            reinterpret_cast<void*>(MyStatfs),
            reinterpret_cast<void**>(&orig_statfs));
    if (g_hide_vpn) {
        HookSym("libc.so", "getifaddrs",
                reinterpret_cast<void*>(MyGetifaddrs),
                reinterpret_cast<void**>(&orig_getifaddrs));
        HookSym("libc.so", "if_nametoindex",
                reinterpret_cast<void*>(MyIfNameToIndex),
                reinterpret_cast<void**>(&orig_if_nametoindex));
    }

    if (!g_vulkan_device_name.empty()) {
        HookSym("libvulkan.so", "vkGetPhysicalDeviceProperties",
                reinterpret_cast<void*>(MyVkGetProps),
                reinterpret_cast<void**>(&orig_vk_get_props));
        HookSym("libvulkan.so", "vkGetPhysicalDeviceProperties2",
                reinterpret_cast<void*>(MyVkGetProps2),
                reinterpret_cast<void**>(&orig_vk_get_props2));
        HookSym("libvulkan.so", "vkGetPhysicalDeviceProperties2KHR",
                reinterpret_cast<void*>(MyVkGetProps2),
                reinterpret_cast<void**>(&orig_vk_get_props2));
    }
}

std::string JStringToStd(JNIEnv* env, jstring s) {
    if (s == nullptr) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string result = chars != nullptr ? chars : "";
    if (chars != nullptr) env->ReleaseStringUTFChars(s, chars);
    return result;
}

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    shadowhook_init(SHADOWHOOK_MODE_SHARED, false);
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_killua_dev_confundo_hooks_NativeBridge_nativeInstall(
        JNIEnv* env, jclass /*clazz*/,
        jobjectArray keys, jobjectArray values,
        jstring cacheDir, jstring kernel, jstring kernelVersion,
        jint cpuCores, jlong cpuMaxFreqKhz, jlong memTotalBytes,
        jlong storageTotalBytes, jlong storageFreeBytes,
        jstring vulkanDeviceName, jboolean hideVpn) {
    bool expected = false;
    if (!g_installed.compare_exchange_strong(expected, true)) {
        return JNI_TRUE;  // 已安装，幂等返回。
    }

    g_cache_dir = JStringToStd(env, cacheDir);
    g_kernel = JStringToStd(env, kernel);
    g_kernel_version = JStringToStd(env, kernelVersion);
    g_cpu_cores = cpuCores > 0 ? cpuCores : 0;
    g_cpu_max_freq_khz = cpuMaxFreqKhz > 0 ? cpuMaxFreqKhz : 0;
    g_mem_total_bytes = memTotalBytes > 0 ? memTotalBytes : 0;
    g_storage_total_bytes = storageTotalBytes > 0 ? storageTotalBytes : 0;
    g_storage_free_bytes = storageFreeBytes > 0 ? storageFreeBytes : 0;
    g_vulkan_device_name = JStringToStd(env, vulkanDeviceName);
    g_hide_vpn = hideVpn == JNI_TRUE;

    jsize count = keys != nullptr ? env->GetArrayLength(keys) : 0;
    for (jsize i = 0; i < count; ++i) {
        auto key = reinterpret_cast<jstring>(env->GetObjectArrayElement(keys, i));
        auto value = reinterpret_cast<jstring>(env->GetObjectArrayElement(values, i));
        std::string k = JStringToStd(env, key);
        std::string v = JStringToStd(env, value);
        if (!k.empty()) g_props[k] = v;
        if (key != nullptr) env->DeleteLocalRef(key);
        if (value != nullptr) env->DeleteLocalRef(value);
    }

    InstallHooks();
    LOGI("native install done, %zu props", g_props.size());
    return JNI_TRUE;
}
