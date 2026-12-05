#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <jni.h>
#include <link.h>
#include <shadowhook.h>

#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#define LOG_TAG "GvFlutterNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct FlutterLibInfo {
    bool found = false;
    uintptr_t base = 0;
    std::string path;
    std::vector<std::pair<uintptr_t, size_t>> roSegments;
};

std::mutex g_mutex;
bool g_initialized = false;
std::unordered_map<std::string, std::string> g_textRules;

int phdrCallback(struct dl_phdr_info* info, size_t /*size*/, void* data) {
    if (!info || !info->dlpi_name) return 0;
    if (std::strstr(info->dlpi_name, "libflutter.so") == nullptr) return 0;

    auto* out = static_cast<FlutterLibInfo*>(data);
    out->found = true;
    out->base = static_cast<uintptr_t>(info->dlpi_addr);
    out->path = info->dlpi_name;
    out->roSegments.clear();
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr)& phdr = info->dlpi_phdr[i];
        if (phdr.p_type == PT_LOAD && (phdr.p_flags & PF_R) != 0 && (phdr.p_flags & PF_W) == 0) {
            out->roSegments.emplace_back(
                static_cast<uintptr_t>(info->dlpi_addr + phdr.p_vaddr),
                static_cast<size_t>(phdr.p_memsz)
            );
        }
    }
    return 1; // stop iteration
}

uintptr_t findAsciiInSegments(const FlutterLibInfo& info, const char* needle) {
    const size_t nlen = std::strlen(needle);
    if (nlen == 0) return 0;
    for (const auto& seg : info.roSegments) {
        if (seg.second < nlen) continue;
        const auto* start = reinterpret_cast<const char*>(seg.first);
        const auto* hit = static_cast<const char*>(std::memmem(start, seg.second, needle, nlen));
        if (hit != nullptr) {
            return reinterpret_cast<uintptr_t>(hit);
        }
    }
    return 0;
}

std::string probeFlutterLibrary() {
    FlutterLibInfo info;
    dl_iterate_phdr(phdrCallback, &info);
    if (!info.found) {
        LOGI("probe: libflutter.so not loaded yet");
        return "libflutter.so not loaded";
    }

    LOGI("probe: found %s base=0x%zx roSegments=%zu",
         info.path.c_str(), static_cast<size_t>(info.base), info.roSegments.size());

    // 探查现代 Flutter 3.x libflutter.so 中跨 App 100% 保留的 C++ 绑定锚点
    // （已于 TB711FU 真机跨 4 款 Flutter App 实测验证，旧版下划线名已废弃）
    static const char* kAnchors[] = {
        "Canvas::drawTextBlob",
        "Canvas::drawImage",
        "Canvas::drawRect",
        "Canvas::drawPicture",
        "SceneBuilder::pushOpacity",
        "ParagraphBuilder::addPlaceholder",
        "Paragraph::getLineBoundary",
        "FlutterJNI",
    };

    std::string summary = "base=0x" + std::to_string(info.base) + " anchors=";
    int hits = 0;
    for (const char* anchor : kAnchors) {
        uintptr_t addr = findAsciiInSegments(info, anchor);
        if (addr != 0) {
            hits++;
            uintptr_t offset = addr - info.base;
            LOGI("probe: anchor %-26s @ +0x%zx", anchor, static_cast<size_t>(offset));
            if (hits > 1) summary += ",";
            summary += anchor;
        } else {
            LOGI("probe: anchor %-26s NOT FOUND", anchor);
        }
    }
    if (hits == 0) summary += "none";
    return summary;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_godviewer_app_target_flutter_FlutterNativeProbe_nativeInit(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_initialized) return 0;

    int rc = shadowhook_init(SHADOWHOOK_MODE_UNIQUE, false);
    if (rc != 0) {
        int err = shadowhook_get_errno();
        LOGE("shadowhook_init failed rc=%d errno=%d (%s)",
             rc, err, shadowhook_to_errmsg(err));
        return rc;
    }
    g_initialized = true;
    LOGI("shadowhook_init ok (version=%s)", shadowhook_get_version());
    return 0;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_godviewer_app_target_flutter_FlutterNativeProbe_nativeProbe(
    JNIEnv* env,
    jobject /*thiz*/
) {
    std::string result = probeFlutterLibrary();
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_godviewer_app_target_flutter_FlutterNativeProbe_nativeSetTextRule(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jFrom,
    jstring jTo
) {
    if (!jFrom || !jTo) return;
    const char* from = env->GetStringUTFChars(jFrom, nullptr);
    const char* to = env->GetStringUTFChars(jTo, nullptr);
    if (from && to) {
        std::lock_guard<std::mutex> lock(g_mutex);
        g_textRules[from] = to;
        LOGI("text rule registered: '%s' -> '%s' (total=%zu)", from, to, g_textRules.size());
    }
    if (from) env->ReleaseStringUTFChars(jFrom, from);
    if (to) env->ReleaseStringUTFChars(jTo, to);
}

extern "C" JNIEXPORT void JNICALL
Java_com_godviewer_app_target_flutter_FlutterNativeProbe_nativeClearTextRules(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_textRules.clear();
    LOGI("text rules cleared");
}
