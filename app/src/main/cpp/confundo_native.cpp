#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <link.h>
#include <net/if.h>
#include <sys/inotify.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <sys/utsname.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan_core.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstdarg>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <unordered_map>
#include <unordered_set>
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
std::string g_cpu_model;           // /proc/cpuinfo Hardware / model name 伪装行
std::string g_vulkan_device_name;  // 与 GL_RENDERER 对齐的 Vulkan deviceName
std::string g_gl_vendor;
std::string g_gl_renderer;
std::string g_gl_version;
long g_cpu_cores = 0;
long long g_cpu_max_freq_khz = 0;
long long g_mem_total_bytes = 0;
long long g_storage_total_bytes = 0;
long long g_storage_free_bytes = 0;
long long g_boot_offset_ms = 0;
bool g_hide_vpn = false;
bool g_hide_env_traces = false;
std::atomic<bool> g_installed{false};
std::atomic<bool> g_props_ready{false};
std::atomic<bool> g_block_screen_capture{false};
std::atomic<bool> g_prop_hooks_installed{false};
std::atomic<bool> g_open_hooks_installed{false};
std::atomic<bool> g_stat_hooks_installed{false};
std::atomic<bool> g_inotify_hooks_installed{false};

std::mutex g_config_mu;
std::mutex g_cpu_dir_mu;
std::unordered_set<DIR*> g_cpu_dirs;

constexpr int kFastInotifyFdCap = 4096;
std::atomic<int> g_inotify_fd_count{0};
std::atomic<bool> g_fast_inotify_fds[kFastInotifyFdCap];
std::mutex g_inotify_mu;
std::unordered_set<int> g_overflow_inotify_fds;
std::unordered_map<int, std::unordered_set<int>> g_fake_watches;
std::atomic<int> g_next_fake_wd{0x20000000};

thread_local bool tls_bypass = false;

const char* kMapsHideMarkers[] = {
        "libconfundo", "libshadowhook", "confundo_lib", "confundo_native",
        "shadowhook", "riru", "zygisk", "lsplant", "lsposed", "xposed", "edxp",
        "edxposed", "shamiko", "frida", "gadget", "gum-js-loop", "substrate",
        "cydia", "kernelsu", "apatch", "v4l2loopback", "virtualcamera",
};

const char* kSensitiveExactPaths[] = {
        "/sbin/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/system/sbin/su",
        "/vendor/bin/su",
        "/product/bin/su",
        "/odm/bin/su",
        "/system_ext/bin/su",
        "/data/local/xbin/su",
        "/data/local/bin/su",
        "/data/local/su",
        "/su/bin/su",
        "/sbin/magisk",
        "/system/bin/magisk",
        "/data/adb/magisk",
        "/data/adb/ksu",
        "/data/adb/ksud",
        "/data/adb/apd",
        "/data/adb/ap",
        "/data/adb/lspd",
        "/data/adb/riru",
        "/data/adb/modules",
        "/system/app/Superuser.apk",
        "/system/app/SuperSU.apk",
        "/system/framework/XposedBridge.jar",
        "/system/framework/org.lineageos.platform.jar",
        "/system/framework/org.cyanogenmod.platform.jar",
        "/system/framework/org.mokee.platform.jar",
        "/dev/qemu_pipe",
        "/dev/qemu_trace",
        "/dev/socket/qemud",
        "/dev/socket/baseband_genyd",
        "/dev/bstmods",
        "/dev/vboxguest",
        "/dev/vboxuser",
        "/.dockerenv",
        "/acct/docker",
        "/dev/cpuset/docker",
};

const char* kSensitiveFragments[] = {
        "/magisk", "/kernelsu", "/apatch", "/lsposed", "/edxposed",
        "/xposedbridge", "/zygisk", "/shamiko", "/frida",
        "redfinger", "haimawan", "longene", "anbox", "nox_property", "qemu_pipe",
};

const char* kScreenCaptureTokens[] = {
        "screenshot", "screen_shot", "screen-shot",
        "screenrecord", "screen_record", "screen-record",
        "screencap", "screen_capture", "screencapture",
        "screen recording", "\xe6\x88\xaa\xe5\xb1\x8f", "\xe5\xbd\x95\xe5\xb1\x8f",
};

const char* kScreenCaptureProcTokens[] = {
        "screenrecord", "scrcpy", "minicap", "screencap",
        "systemui:screenshot", "screenrecorder",
};

const char* kScreenCaptureArtifactFragments[] = {
        "/data/local/tmp/scrcpy",
        "/data/local/tmp/minicap",
        "/data/local/tmp/screenrecord",
        "/tmp/scrcpy",
};

bool ContainsIgnoreCase(const std::string& haystack, const char* needle) {
    if (needle == nullptr || *needle == '\0') return false;
    size_t nlen = strlen(needle);
    if (haystack.size() < nlen) return false;
    for (size_t i = 0; i + nlen <= haystack.size(); ++i) {
        bool match = true;
        for (size_t j = 0; j < nlen; ++j) {
            unsigned char c1 = static_cast<unsigned char>(haystack[i + j]);
            unsigned char c2 = static_cast<unsigned char>(needle[j]);
            if (std::tolower(c1) != std::tolower(c2)) {
                match = false;
                break;
            }
        }
        if (match) return true;
    }
    return false;
}

bool EndsWith(const char* s, const char* suffix) {
    if (s == nullptr || suffix == nullptr) return false;
    size_t ls = strlen(s), lf = strlen(suffix);
    return ls >= lf && strcmp(s + (ls - lf), suffix) == 0;
}

bool IsSensitiveEnvPath(const char* raw_path) {
    if (raw_path == nullptr || *raw_path == '\0') return false;
    std::string p(raw_path);
    while (p.size() > 1 && p.back() == '/') p.pop_back();
    for (const char* exact : kSensitiveExactPaths) {
        if (p == exact) return true;
    }
    if (p.size() > 3 && p.compare(p.size() - 3, 3, "/su") == 0) {
        std::string dir = p.substr(0, p.size() - 3);
        if (EndsWith(dir.c_str(), "/bin") || EndsWith(dir.c_str(), "/xbin") ||
            EndsWith(dir.c_str(), "/sbin")) {
            return true;
        }
    }
    for (const char* frag : kSensitiveFragments) {
        if (ContainsIgnoreCase(p, frag)) return true;
    }
    return false;
}

bool IsReadOnlySystemPath(const char* raw_path) {
    if (raw_path == nullptr) return false;
    const char* prefixes[] = {"/system", "/system_ext", "/vendor", "/product", "/odm"};
    for (const char* pre : prefixes) {
        size_t len = strlen(pre);
        if (strncmp(raw_path, pre, len) == 0 &&
            (raw_path[len] == '\0' || raw_path[len] == '/')) {
            return true;
        }
    }
    return false;
}

const std::string* LookupScreenCaptureProp(const char* name) {
    static const std::unordered_map<std::string, std::string> kCaptureProps = {
            {"init.svc.screenrecord", "stopped"},
            {"init.svc.wfdservice", "stopped"},
            {"sys.screenrecord.running", "0"},
            {"persist.sys.screenrecord", "0"},
            {"sys.oplus.screenrecorder", "0"},
            {"sys.miui.screenrecorder", "0"},
            {"sys.screen_recording", "0"},
            {"sys.display.wfd", "0"},
    };
    auto it = kCaptureProps.find(name);
    return it == kCaptureProps.end() ? nullptr : &it->second;
}

const std::string* LookupProp(const char* name) {
    if (name == nullptr) return nullptr;
    if (g_props_ready.load(std::memory_order_acquire)) {
        auto it = g_props.find(name);
        if (it != g_props.end()) return &it->second;
    }
    if (g_block_screen_capture.load(std::memory_order_relaxed)) {
        return LookupScreenCaptureProp(name);
    }
    return nullptr;
}

bool IsScreenCaptureText(const std::string& text) {
    if (text.empty()) return false;
    for (const char* tok : kScreenCaptureTokens) {
        if (ContainsIgnoreCase(text, tok)) return true;
    }
    return false;
}

bool IsScreenCapturePath(const char* path) {
    if (path == nullptr || *path == '\0') return false;
    return IsScreenCaptureText(std::string(path));
}

bool IsOtherProcInfoPath(const char* path) {
    if (path == nullptr || strncmp(path, "/proc/", 6) != 0) return false;
    const char* p = path + 6;
    if (!std::isdigit(static_cast<unsigned char>(*p))) return false;
    char* end = nullptr;
    long pid = std::strtol(p, &end, 10);
    if (end == p || *end != '/' || pid <= 0 || pid == getpid()) return false;
    return strcmp(end, "/cmdline") == 0 || strcmp(end, "/comm") == 0;
}

bool IsVpnInterface(const char* name) {
    if (name == nullptr) return false;
    return strncmp(name, "tun", 3) == 0 ||
           strncmp(name, "tap", 3) == 0 ||
           strncmp(name, "ppp", 3) == 0 ||
           strncmp(name, "wg", 2) == 0 ||
           strncmp(name, "ipsec", 5) == 0 ||
           strncmp(name, "utun", 4) == 0;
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

long long ParseMemKbLine(const std::string& line) {
    size_t colon = line.find(':');
    if (colon == std::string::npos) return -1;
    const char* p = line.c_str() + colon + 1;
    while (*p == ' ' || *p == '\t') ++p;
    char* end = nullptr;
    long long v = std::strtoll(p, &end, 10);
    return end != p ? v : -1;
}

std::string BuildSpoofedMeminfo() {
    std::string content = ReadRealFile("/proc/meminfo");
    if (content.empty() || g_mem_total_bytes <= 0) return {};
    const long long target_total_kb = g_mem_total_bytes / 1024;

    long long real_total_kb = 0;
    long long real_avail_kb = 0;
    long long real_free_kb = 0;
    {
        std::stringstream scan(content);
        std::string l;
        while (std::getline(scan, l)) {
            if (l.rfind("MemTotal:", 0) == 0) real_total_kb = ParseMemKbLine(l);
            else if (l.rfind("MemAvailable:", 0) == 0) real_avail_kb = ParseMemKbLine(l);
            else if (l.rfind("MemFree:", 0) == 0) real_free_kb = ParseMemKbLine(l);
        }
    }

    double avail_ratio = (real_total_kb > 0 && real_avail_kb > 0)
            ? std::clamp(static_cast<double>(real_avail_kb) / static_cast<double>(real_total_kb), 0.22, 0.68)
            : 0.45;
    double free_ratio = (real_total_kb > 0 && real_free_kb > 0)
            ? std::clamp(static_cast<double>(real_free_kb) / static_cast<double>(real_total_kb), 0.05, avail_ratio * 0.65)
            : 0.14;
    const long long target_avail_kb = std::max(65536LL, static_cast<long long>(target_total_kb * avail_ratio));
    const long long target_free_kb = std::max(32768LL, std::min(target_avail_kb - 16384LL, static_cast<long long>(target_total_kb * free_ratio)));

    std::stringstream in(content);
    std::stringstream out;
    std::string line;
    bool replaced = false;
    while (std::getline(in, line)) {
        if (line.rfind("MemTotal:", 0) == 0) {
            out << "MemTotal:       " << target_total_kb << " kB\n";
            replaced = true;
        } else if (line.rfind("MemAvailable:", 0) == 0) {
            out << "MemAvailable:   " << target_avail_kb << " kB\n";
        } else if (line.rfind("MemFree:", 0) == 0) {
            out << "MemFree:        " << target_free_kb << " kB\n";
        } else {
            out << line << '\n';
        }
    }
    return replaced ? out.str() : std::string();
}

std::string RewriteCpuModelLines(const std::string& text) {
    if (g_cpu_model.empty()) return text;
    std::stringstream in(text);
    std::stringstream out;
    std::string line;
    bool saw_hardware = false;
    while (std::getline(in, line)) {
        std::string trimmed = line;
        size_t b = trimmed.find_first_not_of(" \t");
        if (b != std::string::npos) trimmed.erase(0, b);
        if (trimmed.rfind("Hardware", 0) == 0 && trimmed.find(':') != std::string::npos) {
            out << "Hardware\t: " << g_cpu_model << '\n';
            saw_hardware = true;
        } else if (trimmed.rfind("model name", 0) == 0 && trimmed.find(':') != std::string::npos) {
            out << "model name\t: " << g_cpu_model << '\n';
        } else {
            out << line << '\n';
        }
    }
    std::string res = out.str();
    if (!saw_hardware) {
        res += "Hardware\t: " + g_cpu_model + "\n";
    }
    return res;
}

std::string BuildSpoofedCpuinfo() {
    if (g_cpu_cores <= 0 && g_cpu_model.empty()) return {};
    std::string content = ReadRealFile("/proc/cpuinfo");
    if (content.empty()) return {};
    if (g_cpu_cores <= 0) {
        return RewriteCpuModelLines(content);
    }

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
    if (blocks.empty()) return RewriteCpuModelLines(content);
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
    return RewriteCpuModelLines(out.str());
}

std::string BuildSpoofedCpuRange() {
    if (g_cpu_cores <= 0) return {};
    if (g_cpu_cores == 1) return "0\n";
    return "0-" + std::to_string(g_cpu_cores - 1) + "\n";
}

bool IsCpuRangePath(const char* path) {
    return strcmp(path, "/sys/devices/system/cpu/possible") == 0 ||
           strcmp(path, "/sys/devices/system/cpu/present") == 0 ||
           strcmp(path, "/sys/devices/system/cpu/online") == 0;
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

// ---- __system_property_get / read / read_callback -----------------------
using PropGetFn = int (*)(const char*, char*);
PropGetFn orig_property_get = nullptr;

int MyPropertyGet(const char* name, char* value) {
    SHADOWHOOK_STACK_SCOPE();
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

using PropReadFn = int (*)(const prop_info*, char*, char*);
PropReadFn orig_prop_read = nullptr;

int MyPropRead(const prop_info* pi, char* name, char* value) {
    SHADOWHOOK_STACK_SCOPE();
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

// ---- uname --------------------------------------------------------------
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

// ---- open / openat（build.prop / proc / sysfs / mounts / status / maps） --
using OpenatFn = int (*)(int, const char*, int, mode_t);
OpenatFn orig_openat = nullptr;
OpenatFn orig_openat64 = nullptr;

bool IsSelfMaps(const char* path) {
    if (strcmp(path, "/proc/self/maps") == 0 || strcmp(path, "/proc/self/smaps") == 0) return true;
    char self_maps[64];
    snprintf(self_maps, sizeof(self_maps), "/proc/%d/maps", getpid());
    if (strcmp(path, self_maps) == 0) return true;
    char self_smaps[64];
    snprintf(self_smaps, sizeof(self_smaps), "/proc/%d/smaps", getpid());
    return strcmp(path, self_smaps) == 0;
}

bool IsSelfStatus(const char* path) {
    if (strcmp(path, "/proc/self/status") == 0) return true;
    char self_st[64];
    snprintf(self_st, sizeof(self_st), "/proc/%d/status", getpid());
    return strcmp(path, self_st) == 0;
}

bool IsMountsPath(const char* path) {
    return strcmp(path, "/proc/mounts") == 0 ||
           strcmp(path, "/proc/self/mounts") == 0 ||
           strcmp(path, "/proc/self/mountinfo") == 0;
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
            if (ContainsIgnoreCase(line, marker)) {
                hide = true;
                break;
            }
        }
        if (!hide) out << line << '\n';
    }
    return out.str();
}

std::string BuildFilteredMounts(const char* path) {
    std::string content = ReadRealFile(path);
    if (content.empty()) return {};
    const char* hide_tokens[] = {
            "magisk", "kernelsu", "ksu", "apatch", "lspd", "lsposed", "riru", "zygisk", "shamiko", "docker",
    };
    std::stringstream in(content);
    std::stringstream out;
    std::string line;
    while (std::getline(in, line)) {
        bool drop = false;
        for (const char* tok : hide_tokens) {
            if (ContainsIgnoreCase(line, tok)) {
                drop = true;
                break;
            }
        }
        if (drop) continue;
        if (line.find(" /system ") != std::string::npos ||
            line.find(" /vendor ") != std::string::npos ||
            line.find(" /product ") != std::string::npos ||
            line.find(" /system_ext ") != std::string::npos) {
            size_t rw = line.find(" rw,");
            if (rw != std::string::npos) line.replace(rw, 4, " ro,");
        }
        out << line << '\n';
    }
    return out.str();
}

std::string BuildFilteredStatus(const char* path) {
    std::string content = ReadRealFile(path);
    if (content.empty()) return {};
    std::stringstream in(content);
    std::stringstream out;
    std::string line;
    while (std::getline(in, line)) {
        if (line.rfind("TracerPid:", 0) == 0) {
            out << "TracerPid:\t0\n";
        } else {
            out << line << '\n';
        }
    }
    return out.str();
}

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

bool IsScreenCaptureArtifactPath(const char* raw_path) {
    if (raw_path == nullptr || *raw_path == '\0') return false;
    std::string p(raw_path);
    for (const char* frag : kScreenCaptureArtifactFragments) {
        if (ContainsIgnoreCase(p, frag)) return true;
    }
    if (IsOtherProcInfoPath(raw_path)) {
        std::string cmd = ReadRealFile(raw_path);
        if (!cmd.empty()) {
            for (const char* tok : kScreenCaptureProcTokens) {
                if (ContainsIgnoreCase(cmd, tok)) return true;
            }
        }
    }
    return false;
}

// 返回值：>= 0 表示返回重定向 fd；-1 表示放行原始调用；-2 表示拦截敏感路径并设置 ENOENT。
int HandleSpoofedPath(const char* pathname, int flags) {
    if (tls_bypass || pathname == nullptr) return -1;
    if (g_hide_env_traces && IsSensitiveEnvPath(pathname)) {
        errno = ENOENT;
        return -2;
    }
    if (g_block_screen_capture.load(std::memory_order_relaxed) &&
        IsScreenCaptureArtifactPath(pathname)) {
        errno = ENOENT;
        return -2;
    }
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
    } else if (IsCpuRangePath(pathname)) {
        content = BuildSpoofedCpuRange();
    } else if ((EndsWith(pathname, "/cpuinfo_max_freq") ||
                EndsWith(pathname, "/scaling_max_freq")) &&
               strstr(pathname, "/cpufreq/") != nullptr) {
        content = BuildSpoofedMaxFreq();
    } else if (IsSelfMaps(pathname)) {
        content = BuildFilteredMaps(pathname);
    } else if (g_hide_env_traces && IsMountsPath(pathname)) {
        content = BuildFilteredMounts(pathname);
    } else if (g_hide_env_traces && IsSelfStatus(pathname)) {
        content = BuildFilteredStatus(pathname);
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
    if (fd == -2) return -1;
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
    if (fd == -2) return -1;
    if (fd >= 0) return fd;
    return orig_open64 != nullptr ? orig_open64(pathname, flags, mode) : -1;
}

int MyOpenat(int dirfd, const char* pathname, int flags, mode_t mode) {
    SHADOWHOOK_STACK_SCOPE();
    int fd = HandleSpoofedPath(pathname, flags);
    if (fd == -2) return -1;
    if (fd >= 0) return fd;
    return orig_openat != nullptr ? orig_openat(dirfd, pathname, flags, mode) : -1;
}

int MyOpenat64(int dirfd, const char* pathname, int flags, mode_t mode) {
    SHADOWHOOK_STACK_SCOPE();
    int fd = HandleSpoofedPath(pathname, flags);
    if (fd == -2) return -1;
    if (fd >= 0) return fd;
    return orig_openat64 != nullptr ? orig_openat64(dirfd, pathname, flags, mode) : -1;
}

// ---- stat / lstat / fstatat / access / faccessat -------------------------
using StatFn = int (*)(const char*, struct stat*);
StatFn orig_stat = nullptr;
StatFn orig_lstat = nullptr;

bool ShouldHideStatOrAccessPath(const char* path) {
    if (tls_bypass || path == nullptr) return false;
    if (g_hide_env_traces && IsSensitiveEnvPath(path)) return true;
    if (g_block_screen_capture.load(std::memory_order_relaxed) &&
        IsScreenCaptureArtifactPath(path)) {
        return true;
    }
    return false;
}

int MyStat(const char* path, struct stat* sb) {
    SHADOWHOOK_STACK_SCOPE();
    if (ShouldHideStatOrAccessPath(path)) {
        errno = ENOENT;
        return -1;
    }
    return orig_stat != nullptr ? orig_stat(path, sb) : -1;
}

int MyLstat(const char* path, struct stat* sb) {
    SHADOWHOOK_STACK_SCOPE();
    if (ShouldHideStatOrAccessPath(path)) {
        errno = ENOENT;
        return -1;
    }
    return orig_lstat != nullptr ? orig_lstat(path, sb) : -1;
}

using FstatatFn = int (*)(int, const char*, struct stat*, int);
FstatatFn orig_fstatat = nullptr;
FstatatFn orig_fstatat64 = nullptr;

int MyFstatat(int dirfd, const char* path, struct stat* sb, int flag) {
    SHADOWHOOK_STACK_SCOPE();
    if (ShouldHideStatOrAccessPath(path)) {
        errno = ENOENT;
        return -1;
    }
    return orig_fstatat != nullptr ? orig_fstatat(dirfd, path, sb, flag) : -1;
}

int MyFstatat64(int dirfd, const char* path, struct stat* sb, int flag) {
    SHADOWHOOK_STACK_SCOPE();
    if (ShouldHideStatOrAccessPath(path)) {
        errno = ENOENT;
        return -1;
    }
    return orig_fstatat64 != nullptr ? orig_fstatat64(dirfd, path, sb, flag) : -1;
}

using AccessFn = int (*)(const char*, int);
AccessFn orig_access = nullptr;

int MyAccess(const char* path, int mode) {
    SHADOWHOOK_STACK_SCOPE();
    if (ShouldHideStatOrAccessPath(path)) {
        errno = ENOENT;
        return -1;
    }
    if (!tls_bypass && g_hide_env_traces && (mode & W_OK) != 0 && IsReadOnlySystemPath(path)) {
        errno = EROFS;
        return -1;
    }
    return orig_access != nullptr ? orig_access(path, mode) : -1;
}

using FaccessatFn = int (*)(int, const char*, int, int);
FaccessatFn orig_faccessat = nullptr;

int MyFaccessat(int dirfd, const char* path, int mode, int flags) {
    SHADOWHOOK_STACK_SCOPE();
    if (ShouldHideStatOrAccessPath(path)) {
        errno = ENOENT;
        return -1;
    }
    if (!tls_bypass && g_hide_env_traces && (mode & W_OK) != 0 && IsReadOnlySystemPath(path)) {
        errno = EROFS;
        return -1;
    }
    return orig_faccessat != nullptr ? orig_faccessat(dirfd, path, mode, flags) : -1;
}

// ---- inotify / read / close（Native 截屏与录屏目录监听屏蔽） ---------------
void TrackInotifyFd(int fd) {
    if (fd < 0) return;
    if (fd < kFastInotifyFdCap) {
        if (!g_fast_inotify_fds[fd].exchange(true, std::memory_order_relaxed)) {
            g_inotify_fd_count.fetch_add(1, std::memory_order_relaxed);
        }
        return;
    }
    std::lock_guard<std::mutex> lk(g_inotify_mu);
    if (g_overflow_inotify_fds.insert(fd).second) {
        g_inotify_fd_count.fetch_add(1, std::memory_order_relaxed);
    }
}

bool IsTrackedInotifyFd(int fd) {
    if (fd < 0 || g_inotify_fd_count.load(std::memory_order_relaxed) == 0) return false;
    if (fd < kFastInotifyFdCap) {
        return g_fast_inotify_fds[fd].load(std::memory_order_relaxed);
    }
    std::lock_guard<std::mutex> lk(g_inotify_mu);
    return g_overflow_inotify_fds.find(fd) != g_overflow_inotify_fds.end();
}

void UntrackInotifyFd(int fd) {
    if (fd < 0 || g_inotify_fd_count.load(std::memory_order_relaxed) == 0) return;
    if (fd < kFastInotifyFdCap) {
        if (!g_fast_inotify_fds[fd].load(std::memory_order_relaxed)) return;
        if (g_fast_inotify_fds[fd].exchange(false, std::memory_order_relaxed)) {
            g_inotify_fd_count.fetch_sub(1, std::memory_order_relaxed);
        }
        std::lock_guard<std::mutex> lk(g_inotify_mu);
        g_fake_watches.erase(fd);
        return;
    }
    std::lock_guard<std::mutex> lk(g_inotify_mu);
    if (g_overflow_inotify_fds.erase(fd) > 0) {
        g_inotify_fd_count.fetch_sub(1, std::memory_order_relaxed);
    }
    g_fake_watches.erase(fd);
}

using InotifyInitFn = int (*)();
using InotifyInit1Fn = int (*)(int);
using InotifyAddWatchFn = int (*)(int, const char*, uint32_t);
using InotifyRmWatchFn = int (*)(int, int);
using ReadFn = ssize_t (*)(int, void*, size_t);
using CloseFn = int (*)(int);

InotifyInitFn orig_inotify_init = nullptr;
InotifyInit1Fn orig_inotify_init1 = nullptr;
InotifyAddWatchFn orig_inotify_add_watch = nullptr;
InotifyRmWatchFn orig_inotify_rm_watch = nullptr;
ReadFn orig_read = nullptr;
CloseFn orig_close = nullptr;

int MyInotifyInit() {
    SHADOWHOOK_STACK_SCOPE();
    int fd = orig_inotify_init != nullptr ? orig_inotify_init() : -1;
    if (fd >= 0) TrackInotifyFd(fd);
    return fd;
}

int MyInotifyInit1(int flags) {
    SHADOWHOOK_STACK_SCOPE();
    int fd = orig_inotify_init1 != nullptr ? orig_inotify_init1(flags) : -1;
    if (fd >= 0) TrackInotifyFd(fd);
    return fd;
}

int MyInotifyAddWatch(int fd, const char* pathname, uint32_t mask) {
    SHADOWHOOK_STACK_SCOPE();
    if (fd >= 0) TrackInotifyFd(fd);
    if (g_block_screen_capture.load(std::memory_order_relaxed) && IsScreenCapturePath(pathname)) {
        int fake_wd = g_next_fake_wd.fetch_add(1, std::memory_order_relaxed);
        std::lock_guard<std::mutex> lk(g_inotify_mu);
        g_fake_watches[fd].insert(fake_wd);
        return fake_wd;
    }
    return orig_inotify_add_watch != nullptr ? orig_inotify_add_watch(fd, pathname, mask) : -1;
}

int MyInotifyRmWatch(int fd, int wd) {
    SHADOWHOOK_STACK_SCOPE();
    if (wd >= 0x20000000) {
        std::lock_guard<std::mutex> lk(g_inotify_mu);
        auto it = g_fake_watches.find(fd);
        if (it != g_fake_watches.end() && it->second.erase(wd) > 0) {
            return 0;
        }
    }
    return orig_inotify_rm_watch != nullptr ? orig_inotify_rm_watch(fd, wd) : -1;
}

ssize_t ReadFilteredInotify(int fd, void* buf, size_t count) {
    if (buf == nullptr || count == 0) {
        return orig_read != nullptr ? orig_read(fd, buf, count) : -1;
    }
    while (true) {
        ssize_t n = orig_read != nullptr ? orig_read(fd, buf, count) : -1;
        if (n <= 0) return n;

        auto* bytes = static_cast<char*>(buf);
        size_t read_off = 0;
        size_t write_off = 0;
        while (read_off + sizeof(struct inotify_event) <= static_cast<size_t>(n)) {
            struct inotify_event ev;
            memcpy(&ev, bytes + read_off, sizeof(ev));
            size_t rec_len = sizeof(struct inotify_event) + ev.len;
            if (read_off + rec_len > static_cast<size_t>(n)) {
                size_t rem = static_cast<size_t>(n) - read_off;
                if (write_off != read_off) memmove(bytes + write_off, bytes + read_off, rem);
                write_off += rem;
                break;
            }
            bool drop = false;
            if (ev.len > 0) {
                const char* name_ptr = bytes + read_off + sizeof(struct inotify_event);
                size_t name_len = strnlen(name_ptr, ev.len);
                if (IsScreenCaptureText(std::string(name_ptr, name_len))) {
                    drop = true;
                }
            }
            if (!drop) {
                if (write_off != read_off) {
                    memmove(bytes + write_off, bytes + read_off, rec_len);
                }
                write_off += rec_len;
            }
            read_off += rec_len;
        }

        if (write_off > 0) return static_cast<ssize_t>(write_off);

        int fl = fcntl(fd, F_GETFL, 0);
        if (fl >= 0 && (fl & O_NONBLOCK) != 0) {
            errno = EAGAIN;
            return -1;
        }
    }
}

ssize_t MyRead(int fd, void* buf, size_t count) {
    SHADOWHOOK_STACK_SCOPE();
    if (tls_bypass || !g_block_screen_capture.load(std::memory_order_relaxed) ||
        !IsTrackedInotifyFd(fd)) {
        return orig_read != nullptr ? orig_read(fd, buf, count) : -1;
    }
    return ReadFilteredInotify(fd, buf, count);
}

int MyClose(int fd) {
    SHADOWHOOK_STACK_SCOPE();
    if (fd >= 0) UntrackInotifyFd(fd);
    return orig_close != nullptr ? orig_close(fd) : -1;
}

// ---- opendir / readdir / closedir（过滤 /sys/devices/system/cpu/cpuN） ---
using OpendirFn = DIR* (*)(const char*);
OpendirFn orig_opendir = nullptr;

using ReaddirFn = struct dirent* (*)(DIR*);
ReaddirFn orig_readdir = nullptr;
ReaddirFn orig_readdir64 = nullptr;

using ClosedirFn = int (*)(DIR*);
ClosedirFn orig_closedir = nullptr;

bool ShouldSkipCpuDirent(const char* name) {
    if (name == nullptr || strncmp(name, "cpu", 3) != 0) return false;
    const char* p = name + 3;
    if (*p == '\0') return false;
    for (const char* c = p; *c != '\0'; ++c) {
        if (!std::isdigit(static_cast<unsigned char>(*c))) return false;
    }
    long idx = std::strtol(p, nullptr, 10);
    return g_cpu_cores > 0 && idx >= g_cpu_cores;
}

DIR* MyOpendir(const char* name) {
    SHADOWHOOK_STACK_SCOPE();
    DIR* dir = orig_opendir != nullptr ? orig_opendir(name) : nullptr;
    if (dir != nullptr && name != nullptr && g_cpu_cores > 0) {
        std::string p(name);
        while (p.size() > 1 && p.back() == '/') p.pop_back();
        if (p == "/sys/devices/system/cpu") {
            std::lock_guard<std::mutex> lk(g_cpu_dir_mu);
            g_cpu_dirs.insert(dir);
        }
    }
    return dir;
}

bool IsTrackedCpuDir(DIR* dir) {
    if (dir == nullptr || g_cpu_cores <= 0) return false;
    std::lock_guard<std::mutex> lk(g_cpu_dir_mu);
    return g_cpu_dirs.find(dir) != g_cpu_dirs.end();
}

struct dirent* MyReaddir(DIR* dir) {
    SHADOWHOOK_STACK_SCOPE();
    if (orig_readdir == nullptr) return nullptr;
    bool filter_cpu = IsTrackedCpuDir(dir);
    while (true) {
        struct dirent* ent = orig_readdir(dir);
        if (ent == nullptr) return nullptr;
        if (filter_cpu && ShouldSkipCpuDirent(ent->d_name)) continue;
        return ent;
    }
}

struct dirent* MyReaddir64(DIR* dir) {
    SHADOWHOOK_STACK_SCOPE();
    if (orig_readdir64 == nullptr) return nullptr;
    bool filter_cpu = IsTrackedCpuDir(dir);
    while (true) {
        struct dirent* ent = orig_readdir64(dir);
        if (ent == nullptr) return nullptr;
        if (filter_cpu && ShouldSkipCpuDirent(ent->d_name)) continue;
        return ent;
    }
}

int MyClosedir(DIR* dir) {
    SHADOWHOOK_STACK_SCOPE();
    if (dir != nullptr) {
        std::lock_guard<std::mutex> lk(g_cpu_dir_mu);
        g_cpu_dirs.erase(dir);
    }
    return orig_closedir != nullptr ? orig_closedir(dir) : -1;
}

// ---- sysconf / statvfs / statvfs64 / statfs / statfs64 -------------------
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
StatvfsFn orig_statvfs64 = nullptr;

void PatchStatvfsBuf(struct statvfs* buf) {
    if (buf == nullptr || g_storage_total_bytes <= 0) return;
    unsigned long frsize = buf->f_frsize != 0 ? buf->f_frsize : 4096UL;
    buf->f_blocks = static_cast<fsblkcnt_t>(g_storage_total_bytes / frsize);
    buf->f_bfree = static_cast<fsblkcnt_t>(g_storage_free_bytes / frsize);
    buf->f_bavail = static_cast<fsblkcnt_t>(g_storage_free_bytes / frsize);
}

int MyStatvfs(const char* path, struct statvfs* buf) {
    SHADOWHOOK_STACK_SCOPE();
    int r = orig_statvfs != nullptr ? orig_statvfs(path, buf) : -1;
    if (r == 0 && IsDataPath(path)) PatchStatvfsBuf(buf);
    return r;
}

int MyStatvfs64(const char* path, struct statvfs* buf) {
    SHADOWHOOK_STACK_SCOPE();
    int r = orig_statvfs64 != nullptr ? orig_statvfs64(path, buf) : -1;
    if (r == 0 && IsDataPath(path)) PatchStatvfsBuf(buf);
    return r;
}

using StatfsFn = int (*)(const char*, struct statfs*);
StatfsFn orig_statfs = nullptr;
StatfsFn orig_statfs64 = nullptr;

void PatchStatfsBuf(struct statfs* buf) {
    if (buf == nullptr || g_storage_total_bytes <= 0) return;
    unsigned long bsize = buf->f_bsize != 0 ? static_cast<unsigned long>(buf->f_bsize) : 4096UL;
    buf->f_blocks = static_cast<uint64_t>(g_storage_total_bytes / bsize);
    buf->f_bfree = static_cast<uint64_t>(g_storage_free_bytes / bsize);
    buf->f_bavail = static_cast<uint64_t>(g_storage_free_bytes / bsize);
}

int MyStatfs(const char* path, struct statfs* buf) {
    SHADOWHOOK_STACK_SCOPE();
    int r = orig_statfs != nullptr ? orig_statfs(path, buf) : -1;
    if (r == 0 && IsDataPath(path)) PatchStatfsBuf(buf);
    return r;
}

int MyStatfs64(const char* path, struct statfs* buf) {
    SHADOWHOOK_STACK_SCOPE();
    int r = orig_statfs64 != nullptr ? orig_statfs64(path, buf) : -1;
    if (r == 0 && IsDataPath(path)) PatchStatfsBuf(buf);
    return r;
}

// ---- clock_gettime（仅偏移 CLOCK_BOOTTIME，决不触碰 CLOCK_MONOTONIC） ----
using ClockGettimeFn = int (*)(clockid_t, struct timespec*);
ClockGettimeFn orig_clock_gettime = nullptr;

int MyClockGettime(clockid_t clk_id, struct timespec* tp) {
    SHADOWHOOK_STACK_SCOPE();
    int r = orig_clock_gettime != nullptr ? orig_clock_gettime(clk_id, tp) : -1;
    if (r == 0 && tp != nullptr && g_boot_offset_ms != 0 &&
        (clk_id == CLOCK_BOOTTIME || clk_id == CLOCK_BOOTTIME_ALARM)) {
        long long total_ns = static_cast<long long>(tp->tv_sec) * 1000000000LL +
                             static_cast<long long>(tp->tv_nsec) +
                             g_boot_offset_ms * 1000000LL;
        if (total_ns < 1000000000LL) total_ns = 1000000000LL;
        tp->tv_sec = static_cast<time_t>(total_ns / 1000000000LL);
        tp->tv_nsec = static_cast<long>(total_ns % 1000000000LL);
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

// ---- OpenGL ES glGetString（libGLESv2.so / libGLESv1_CM.so） -------------
using GlGetStringFn = const unsigned char* (*)(unsigned int);
GlGetStringFn orig_gles2_get_string = nullptr;
GlGetStringFn orig_gles1_get_string = nullptr;

const unsigned char* LookupGlString(unsigned int name) {
    switch (name) {
        case 0x1F00:  // GL_VENDOR
            return g_gl_vendor.empty() ? nullptr
                                       : reinterpret_cast<const unsigned char*>(g_gl_vendor.c_str());
        case 0x1F01:  // GL_RENDERER
            return g_gl_renderer.empty() ? nullptr
                                         : reinterpret_cast<const unsigned char*>(g_gl_renderer.c_str());
        case 0x1F02:  // GL_VERSION
            return g_gl_version.empty() ? nullptr
                                        : reinterpret_cast<const unsigned char*>(g_gl_version.c_str());
        default:
            return nullptr;
    }
}

const unsigned char* MyGles2GetString(unsigned int name) {
    SHADOWHOOK_STACK_SCOPE();
    if (const unsigned char* s = LookupGlString(name)) return s;
    return orig_gles2_get_string != nullptr ? orig_gles2_get_string(name) : nullptr;
}

const unsigned char* MyGles1GetString(unsigned int name) {
    SHADOWHOOK_STACK_SCOPE();
    if (const unsigned char* s = LookupGlString(name)) return s;
    return orig_gles1_get_string != nullptr ? orig_gles1_get_string(name) : nullptr;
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

void InstallPropHooks() {
    bool expected = false;
    if (!g_prop_hooks_installed.compare_exchange_strong(expected, true)) return;
    HookSym("libc.so", "__system_property_get",
            reinterpret_cast<void*>(MyPropertyGet),
            reinterpret_cast<void**>(&orig_property_get));
    HookSym("libc.so", "__system_property_read",
            reinterpret_cast<void*>(MyPropRead),
            reinterpret_cast<void**>(&orig_prop_read));
    HookSym("libc.so", "__system_property_read_callback",
            reinterpret_cast<void*>(MyPropReadCallback),
            reinterpret_cast<void**>(&orig_prop_read_cb));
}

void InstallOpenHooks() {
    bool expected = false;
    if (!g_open_hooks_installed.compare_exchange_strong(expected, true)) return;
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
}

void InstallStatHooks() {
    bool expected = false;
    if (!g_stat_hooks_installed.compare_exchange_strong(expected, true)) return;
    HookSym("libc.so", "stat",
            reinterpret_cast<void*>(MyStat),
            reinterpret_cast<void**>(&orig_stat));
    HookSym("libc.so", "lstat",
            reinterpret_cast<void*>(MyLstat),
            reinterpret_cast<void**>(&orig_lstat));
    HookSym("libc.so", "fstatat",
            reinterpret_cast<void*>(MyFstatat),
            reinterpret_cast<void**>(&orig_fstatat));
    HookSym("libc.so", "fstatat64",
            reinterpret_cast<void*>(MyFstatat64),
            reinterpret_cast<void**>(&orig_fstatat64));
    HookSym("libc.so", "access",
            reinterpret_cast<void*>(MyAccess),
            reinterpret_cast<void**>(&orig_access));
    HookSym("libc.so", "faccessat",
            reinterpret_cast<void*>(MyFaccessat),
            reinterpret_cast<void**>(&orig_faccessat));
}

void InstallInotifyHooks() {
    bool expected = false;
    if (!g_inotify_hooks_installed.compare_exchange_strong(expected, true)) return;
    HookSym("libc.so", "inotify_init",
            reinterpret_cast<void*>(MyInotifyInit),
            reinterpret_cast<void**>(&orig_inotify_init));
    HookSym("libc.so", "inotify_init1",
            reinterpret_cast<void*>(MyInotifyInit1),
            reinterpret_cast<void**>(&orig_inotify_init1));
    HookSym("libc.so", "inotify_add_watch",
            reinterpret_cast<void*>(MyInotifyAddWatch),
            reinterpret_cast<void**>(&orig_inotify_add_watch));
    HookSym("libc.so", "inotify_rm_watch",
            reinterpret_cast<void*>(MyInotifyRmWatch),
            reinterpret_cast<void**>(&orig_inotify_rm_watch));
    HookSym("libc.so", "read",
            reinterpret_cast<void*>(MyRead),
            reinterpret_cast<void**>(&orig_read));
    HookSym("libc.so", "close",
            reinterpret_cast<void*>(MyClose),
            reinterpret_cast<void**>(&orig_close));
}

void InstallHooks() {
    InstallPropHooks();
    HookSym("libc.so", "uname",
            reinterpret_cast<void*>(MyUname),
            reinterpret_cast<void**>(&orig_uname));
    InstallOpenHooks();
    HookSym("libc.so", "sysconf",
            reinterpret_cast<void*>(MySysconf),
            reinterpret_cast<void**>(&orig_sysconf));
    HookSym("libc.so", "statvfs",
            reinterpret_cast<void*>(MyStatvfs),
            reinterpret_cast<void**>(&orig_statvfs));
    HookSym("libc.so", "statvfs64",
            reinterpret_cast<void*>(MyStatvfs64),
            reinterpret_cast<void**>(&orig_statvfs64));
    HookSym("libc.so", "statfs",
            reinterpret_cast<void*>(MyStatfs),
            reinterpret_cast<void**>(&orig_statfs));
    HookSym("libc.so", "statfs64",
            reinterpret_cast<void*>(MyStatfs64),
            reinterpret_cast<void**>(&orig_statfs64));

    if (g_cpu_cores > 0) {
        HookSym("libc.so", "opendir",
                reinterpret_cast<void*>(MyOpendir),
                reinterpret_cast<void**>(&orig_opendir));
        HookSym("libc.so", "readdir",
                reinterpret_cast<void*>(MyReaddir),
                reinterpret_cast<void**>(&orig_readdir));
        HookSym("libc.so", "readdir64",
                reinterpret_cast<void*>(MyReaddir64),
                reinterpret_cast<void**>(&orig_readdir64));
        HookSym("libc.so", "closedir",
                reinterpret_cast<void*>(MyClosedir),
                reinterpret_cast<void**>(&orig_closedir));
    }

    if (g_hide_env_traces) {
        InstallStatHooks();
    }

    if (g_boot_offset_ms != 0) {
        HookSym("libc.so", "clock_gettime",
                reinterpret_cast<void*>(MyClockGettime),
                reinterpret_cast<void**>(&orig_clock_gettime));
    }

    if (g_hide_vpn) {
        HookSym("libc.so", "getifaddrs",
                reinterpret_cast<void*>(MyGetifaddrs),
                reinterpret_cast<void**>(&orig_getifaddrs));
        HookSym("libc.so", "if_nametoindex",
                reinterpret_cast<void*>(MyIfNameToIndex),
                reinterpret_cast<void**>(&orig_if_nametoindex));
    }

    if (!g_gl_vendor.empty() || !g_gl_renderer.empty() || !g_gl_version.empty()) {
        HookSym("libGLESv2.so", "glGetString",
                reinterpret_cast<void*>(MyGles2GetString),
                reinterpret_cast<void**>(&orig_gles2_get_string));
        HookSym("libGLESv1_CM.so", "glGetString",
                reinterpret_cast<void*>(MyGles1GetString),
                reinterpret_cast<void**>(&orig_gles1_get_string));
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

using MmapFn = void* (*)(void*, size_t, int, int, int, off_t);
MmapFn g_orig_sh_mmap = nullptr;

// 使用 raw syscall 读取 /proc/self/maps，避免在 open/read/close 已被 hook 后递归重入。
bool ParseMapsLineRange(const char* line, size_t len, uintptr_t* start_out, uintptr_t* end_out) {
    uintptr_t s = 0, e = 0;
    size_t i = 0;
    auto parse_hex = [&](uintptr_t* out) -> bool {
        size_t digits = 0;
        uintptr_t val = 0;
        while (i < len) {
            char c = line[i];
            uintptr_t d;
            if (c >= '0' && c <= '9') d = static_cast<uintptr_t>(c - '0');
            else if (c >= 'a' && c <= 'f') d = static_cast<uintptr_t>(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') d = static_cast<uintptr_t>(c - 'A' + 10);
            else break;
            val = (val << 4) | d;
            ++i;
            ++digits;
        }
        if (digits == 0) return false;
        *out = val;
        return true;
    };
    if (!parse_hex(&s)) return false;
    if (i >= len || line[i] != '-') return false;
    ++i;
    if (!parse_hex(&e)) return false;
    if (i >= len || line[i] != ' ') return false;
    *start_out = s;
    *end_out = e;
    return true;
}

void* TryMmapHoleInRange(MmapFn orig, uintptr_t hole_start, uintptr_t hole_end,
                         uintptr_t min_addr, uintptr_t max_addr,
                         size_t length, size_t page_size,
                         int prot, int flags, int fd, off_t offset) {
    uintptr_t lo = hole_start > min_addr ? hole_start : min_addr;
    uintptr_t mask = page_size - 1;
    if (lo > UINTPTR_MAX - mask) return MAP_FAILED;
    lo = (lo + mask) & ~mask;
    uintptr_t hi = hole_end < max_addr ? hole_end : max_addr;
    if (lo >= hi || (hi - lo) < length) return MAP_FAILED;

    void* p = orig(reinterpret_cast<void*>(lo), length, prot, flags, fd, offset);
    if (p == MAP_FAILED) return MAP_FAILED;
    uintptr_t got = reinterpret_cast<uintptr_t>(p);
    if (got >= min_addr && got <= max_addr - length) {
        return p;
    }
    munmap(p, length);
    return MAP_FAILED;
}

void* ShadowhookMmapProxy(void* addr, size_t length, int prot, int flags, int fd, off_t offset) {
    MmapFn orig = g_orig_sh_mmap != nullptr ? g_orig_sh_mmap : mmap;
    if (addr == nullptr ||
        (flags & MAP_FIXED) != 0 ||
        (flags & MAP_ANONYMOUS) == 0 ||
        fd != -1 || offset != 0 || length == 0) {
        return orig(addr, length, prot, flags, fd, offset);
    }

    const long ps_raw = sysconf(_SC_PAGESIZE);
    const size_t page_size = ps_raw > 0 ? static_cast<size_t>(ps_raw) : 4096;
    const size_t aligned_len = (length + page_size - 1) & ~(page_size - 1);
    const uintptr_t min_addr = reinterpret_cast<uintptr_t>(addr);
#if defined(__aarch64__)
    constexpr uintptr_t kMaxWindow = 0x10000000ULL;  // ±128MB (B/BL 完整跨度 256MB)
#else
    constexpr uintptr_t kMaxWindow = 0x04000000UL;   // ±32MB (ARM B 完整跨度 64MB)
#endif
    const uintptr_t max_addr =
            (min_addr <= UINTPTR_MAX - kMaxWindow) ? (min_addr + kMaxWindow) : UINTPTR_MAX;

    // 1. 先按原 hint 直接尝试一次，已命中窗口则无需读 maps
    void* direct = orig(addr, length, prot, flags, fd, offset);
    if (direct != MAP_FAILED) {
        uintptr_t got = reinterpret_cast<uintptr_t>(direct);
        if (got >= min_addr && got <= max_addr - aligned_len) {
            return direct;
        }
        munmap(direct, length);
    }

    // 2. 用 raw syscall 顺序扫描 /proc/self/maps，按地址升序找第一个可落位的未映射空洞
    //    仅保留每行前 64 字节解析 "start-end "，避免超长路径行被截断丢弃。
    int mfd = static_cast<int>(syscall(__NR_openat, AT_FDCWD, "/proc/self/maps",
                                       O_RDONLY | O_CLOEXEC, 0));
    if (mfd >= 0) {
        char buf[4096];
        char line[64];
        size_t line_len = 0;
        uintptr_t prev_end = 0;
        void* found = MAP_FAILED;

        while (found == MAP_FAILED) {
            ssize_t n = static_cast<ssize_t>(syscall(__NR_read, mfd, buf, sizeof(buf)));
            if (n <= 0) {
                if (n < 0 && errno == EINTR) continue;
                break;
            }
            for (ssize_t i = 0; i < n; ++i) {
                char c = buf[i];
                if (c == '\n') {
                    if (line_len > 0) {
                        uintptr_t vma_start = 0, vma_end = 0;
                        if (ParseMapsLineRange(line, line_len, &vma_start, &vma_end)) {
                            if (vma_start > prev_end && vma_start > min_addr) {
                                found = TryMmapHoleInRange(orig, prev_end, vma_start,
                                                           min_addr, max_addr,
                                                           aligned_len, page_size,
                                                           prot, flags, fd, offset);
                                if (found != MAP_FAILED) break;
                            }
                            if (vma_end > prev_end) prev_end = vma_end;
                            if (prev_end >= max_addr) break;
                        }
                    }
                    line_len = 0;
                } else if (line_len < sizeof(line)) {
                    line[line_len++] = c;
                }
            }
            if (prev_end >= max_addr) break;
        }
        syscall(__NR_close, mfd);

        if (found == MAP_FAILED && prev_end < max_addr) {
            found = TryMmapHoleInRange(orig, prev_end, max_addr,
                                       min_addr, max_addr,
                                       aligned_len, page_size,
                                       prot, flags, fd, offset);
        }
        if (found != MAP_FAILED) {
            return found;
        }
    }

    return orig(addr, length, prot, flags, fd, offset);
}

bool PatchShadowhookMmapGot() {
    Dl_info info{};
    if (dladdr(reinterpret_cast<void*>(&shadowhook_init), &info) == 0 ||
        info.dli_fbase == nullptr) {
        LOGW("dladdr(shadowhook_init) failed");
        return false;
    }

    auto base = reinterpret_cast<uintptr_t>(info.dli_fbase);
    auto* ehdr = reinterpret_cast<const ElfW(Ehdr)*>(base);
    if (memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0) {
        LOGW("invalid ELF header for libshadowhook");
        return false;
    }

    auto* phdrs = reinterpret_cast<const ElfW(Phdr)*>(base + ehdr->e_phoff);
    uintptr_t load_bias = base;
    for (ElfW(Half) i = 0; i < ehdr->e_phnum; ++i) {
        if (phdrs[i].p_type == PT_LOAD) {
            load_bias = base - phdrs[i].p_vaddr;
            break;
        }
    }

    const ElfW(Dyn)* dyn = nullptr;
    uintptr_t relro_start = 0, relro_end = 0;
    for (ElfW(Half) i = 0; i < ehdr->e_phnum; ++i) {
        const auto& ph = phdrs[i];
        if (ph.p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn)*>(load_bias + ph.p_vaddr);
        } else if (ph.p_type == PT_GNU_RELRO) {
            relro_start = load_bias + ph.p_vaddr;
            relro_end = relro_start + ph.p_memsz;
        }
    }
    if (dyn == nullptr) {
        LOGW("PT_DYNAMIC not found in libshadowhook");
        return false;
    }

    auto fix_ptr = [&](uintptr_t p) -> uintptr_t {
        if (p == 0) return 0;
        return p < load_bias ? (load_bias + p) : p;
    };

    const ElfW(Sym)* symtab = nullptr;
    const char* strtab = nullptr;
    uintptr_t jmprel = 0, pltrelsz = 0, pltrel = 0;
    uintptr_t rela = 0, relasz = 0;
    uintptr_t rel = 0, relsz = 0;

    for (const ElfW(Dyn)* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB:   symtab = reinterpret_cast<const ElfW(Sym)*>(fix_ptr(d->d_un.d_ptr)); break;
            case DT_STRTAB:   strtab = reinterpret_cast<const char*>(fix_ptr(d->d_un.d_ptr)); break;
            case DT_JMPREL:   jmprel = fix_ptr(d->d_un.d_ptr); break;
            case DT_PLTRELSZ: pltrelsz = d->d_un.d_val; break;
            case DT_PLTREL:   pltrel = d->d_un.d_val; break;
            case DT_RELA:     rela = fix_ptr(d->d_un.d_ptr); break;
            case DT_RELASZ:   relasz = d->d_un.d_val; break;
            case DT_REL:      rel = fix_ptr(d->d_un.d_ptr); break;
            case DT_RELSZ:    relsz = d->d_un.d_val; break;
            default: break;
        }
    }
    if (symtab == nullptr || strtab == nullptr) {
        LOGW("SYMTAB/STRTAB missing in libshadowhook");
        return false;
    }

    const long ps_raw = sysconf(_SC_PAGESIZE);
    const size_t page_size = ps_raw > 0 ? static_cast<size_t>(ps_raw) : 4096;
    bool patched = false;

    auto patch_slot = [&](uintptr_t r_offset, size_t sym_idx) -> bool {
        if (sym_idx == 0) return false;
        const char* name = strtab + symtab[sym_idx].st_name;
        if (strcmp(name, "mmap") != 0) return false;

        uintptr_t slot_addr = load_bias + r_offset;
        uintptr_t page_addr = slot_addr & ~(page_size - 1);
        if (mprotect(reinterpret_cast<void*>(page_addr), page_size, PROT_READ | PROT_WRITE) != 0) {
            LOGW("mprotect RW failed for libshadowhook mmap GOT: errno=%d", errno);
            return false;
        }
        auto* slot = reinterpret_cast<MmapFn*>(slot_addr);
        if (g_orig_sh_mmap == nullptr) {
            g_orig_sh_mmap = *slot;
        }
        *slot = &ShadowhookMmapProxy;
        __builtin___clear_cache(reinterpret_cast<char*>(slot_addr),
                                reinterpret_cast<char*>(slot_addr + sizeof(void*)));
        if (relro_start != 0 && slot_addr >= relro_start && slot_addr < relro_end) {
            mprotect(reinterpret_cast<void*>(page_addr), page_size, PROT_READ);
        }
        patched = true;
        return true;
    };

    auto scan_rela = [&](uintptr_t tbl, size_t sz) {
        if (tbl == 0 || sz == 0) return;
        auto* entries = reinterpret_cast<const ElfW(Rela)*>(tbl);
        size_t count = sz / sizeof(ElfW(Rela));
        for (size_t i = 0; i < count; ++i) {
#if defined(__LP64__)
            size_t sym_idx = ELF64_R_SYM(entries[i].r_info);
#else
            size_t sym_idx = ELF32_R_SYM(entries[i].r_info);
#endif
            patch_slot(entries[i].r_offset, sym_idx);
        }
    };

    auto scan_rel = [&](uintptr_t tbl, size_t sz) {
        if (tbl == 0 || sz == 0) return;
        auto* entries = reinterpret_cast<const ElfW(Rel)*>(tbl);
        size_t count = sz / sizeof(ElfW(Rel));
        for (size_t i = 0; i < count; ++i) {
#if defined(__LP64__)
            size_t sym_idx = ELF64_R_SYM(entries[i].r_info);
#else
            size_t sym_idx = ELF32_R_SYM(entries[i].r_info);
#endif
            patch_slot(entries[i].r_offset, sym_idx);
        }
    };

    if (jmprel != 0 && pltrelsz != 0) {
        if (pltrel == DT_RELA) scan_rela(jmprel, pltrelsz);
        else if (pltrel == DT_REL) scan_rel(jmprel, pltrelsz);
    }
    if (!patched) {
        scan_rela(rela, relasz);
        scan_rel(rel, relsz);
    }

    LOGI("PatchShadowhookMmapGot %s (base=%p)", patched ? "OK" : "FAILED", info.dli_fbase);
    return patched;
}

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* /*vm*/, void* /*reserved*/) {
    PatchShadowhookMmapGot();
    shadowhook_init(SHADOWHOOK_MODE_SHARED, false);
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_killua_dev_confundo_hooks_NativeBridge_nativeInstall(
        JNIEnv* env, jclass /*clazz*/,
        jobjectArray keys, jobjectArray values,
        jstring cacheDir, jstring kernel, jstring kernelVersion,
        jint cpuCores, jlong cpuMaxFreqKhz, jstring cpuModel,
        jlong memTotalBytes, jlong storageTotalBytes, jlong storageFreeBytes,
        jstring vulkanDeviceName,
        jstring glVendor, jstring glRenderer, jstring glVersion,
        jlong bootOffsetMs, jboolean hideVpn, jboolean hideEnvTraces) {
    bool expected = false;
    if (!g_installed.compare_exchange_strong(expected, true)) {
        return JNI_TRUE;
    }

    {
        std::lock_guard<std::mutex> lk(g_config_mu);
        std::string dir = JStringToStd(env, cacheDir);
        if (!dir.empty()) g_cache_dir = std::move(dir);
    }
    g_kernel = JStringToStd(env, kernel);
    g_kernel_version = JStringToStd(env, kernelVersion);
    g_cpu_cores = cpuCores > 0 ? cpuCores : 0;
    g_cpu_max_freq_khz = cpuMaxFreqKhz > 0 ? cpuMaxFreqKhz : 0;
    g_cpu_model = JStringToStd(env, cpuModel);
    g_mem_total_bytes = memTotalBytes > 0 ? memTotalBytes : 0;
    g_storage_total_bytes = storageTotalBytes > 0 ? storageTotalBytes : 0;
    g_storage_free_bytes = storageFreeBytes > 0 ? storageFreeBytes : 0;
    g_vulkan_device_name = JStringToStd(env, vulkanDeviceName);
    g_gl_vendor = JStringToStd(env, glVendor);
    g_gl_renderer = JStringToStd(env, glRenderer);
    g_gl_version = JStringToStd(env, glVersion);
    g_boot_offset_ms = bootOffsetMs;
    g_hide_vpn = hideVpn == JNI_TRUE;
    g_hide_env_traces = hideEnvTraces == JNI_TRUE;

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
    g_props_ready.store(true, std::memory_order_release);

    InstallHooks();
    LOGI("native install done, %zu props", g_props.size());
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_killua_dev_confundo_hooks_NativeBridge_nativeInstallScreenCaptureBlock(
        JNIEnv* env, jclass /*clazz*/, jstring cacheDir, jboolean enabled) {
    {
        std::lock_guard<std::mutex> lk(g_config_mu);
        if (g_cache_dir.empty()) {
            std::string dir = JStringToStd(env, cacheDir);
            if (!dir.empty()) g_cache_dir = std::move(dir);
        }
    }
    g_block_screen_capture.store(enabled == JNI_TRUE, std::memory_order_release);
    if (enabled == JNI_TRUE) {
        InstallPropHooks();
        InstallOpenHooks();
        InstallStatHooks();
        InstallInotifyHooks();
        LOGI("native screen-capture block installed");
    }
    return JNI_TRUE;
}
