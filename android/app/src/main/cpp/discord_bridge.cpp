#define DISCORDPP_IMPLEMENTATION

#include <jni.h>
#include <android/log.h>

#include <chrono>
#include <cstdint>
#include <cstdlib>
#include <deque>
#include <memory>
#include <mutex>
#include <string>

#include "discordpp.h"

#define LOG_TAG "HieuMusicDiscord"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Every entry point runs on the Android main thread (PlaybackService's handler),
// so the SDK is never touched concurrently and needs no extra native thread.
//
// Presence goes over the unauthenticated RPC transport to the installed Discord app
// (Social SDK 1.10+ on Android). Calling Client::Connect() is deliberately absent.
namespace {
constexpr uint64_t kApplicationId = 1585383852019552390ULL;
constexpr int64_t kMinPublishGapMs = 2000;
constexpr int64_t kRetryMs = 10000;
constexpr int64_t kRefreshMs = 30000;
constexpr int64_t kSeekThresholdMs = 1500;

struct Presence {
    std::string title;
    std::string imageUrl;
    int64_t startMs = 0;
    int64_t durationMs = 0;
    bool playing = false;
};

std::unique_ptr<discordpp::Client> g_client;
Presence g_sent;
bool g_hasSent = false;
bool g_lastFailed = false;
int64_t g_lastPublishMs = 0;
std::string g_status = "not started";
int g_sendCount = 0;
int g_replyCount = 0;

// Last SDK log lines, shown in the app so failures can be read without adb.
std::mutex g_logMutex;
std::deque<std::string> g_log;

void remember(const std::string& line) {
    std::lock_guard<std::mutex> lock(g_logMutex);
    g_log.push_back(line.substr(0, 200));
    while (g_log.size() > 12) g_log.pop_front();
}

// NewStringUTF needs modified UTF-8; keep the report to printable ASCII.
std::string ascii(std::string text) {
    for (char& c : text) {
        const auto u = static_cast<unsigned char>(c);
        if (u != '\n' && (u < 0x20 || u > 0x7E)) c = '?';
    }
    return text;
}

int64_t unixNowMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();
}

// Discord rejects details/state outside 2..128 characters. Cuts on a UTF-8 boundary.
std::string fitField(std::string text) {
    std::size_t chars = 0;
    std::size_t i = 0;
    while (i < text.size() && chars < 128) {
        ++i;
        while (i < text.size() && (static_cast<unsigned char>(text[i]) & 0xC0) == 0x80) ++i;
        ++chars;
    }
    text.resize(i);
    if (chars < 2) text += " ";
    return text;
}

bool isActive(const Presence& p) {
    return !p.title.empty() && p.playing;
}

bool needsPublish(const Presence& next, int64_t nowMs) {
    if (!g_hasSent) return isActive(next);
    const int64_t age = nowMs - g_lastPublishMs;
    if (age < kMinPublishGapMs) return false;
    if (isActive(next) != isActive(g_sent)) return true;
    if (!isActive(next)) return false;
    if (next.title != g_sent.title || next.imageUrl != g_sent.imageUrl ||
        next.durationMs != g_sent.durationMs) return true;
    if (std::llabs(next.startMs - g_sent.startMs) > kSeekThresholdMs) return true;
    return age >= (g_lastFailed ? kRetryMs : kRefreshMs);
}

void publish(const Presence& p) {
    if (!isActive(p)) {
        g_client->ClearRichPresence();
        g_status = "cleared";
        return;
    }

    discordpp::Activity activity{};
    activity.SetType(discordpp::ActivityTypes::Listening);
    activity.SetName("HieuMusic");
    activity.SetDetails(fitField(p.title));
    activity.SetState("Made By THieu");

    if (!p.imageUrl.empty()) {
        discordpp::ActivityAssets assets{};
        assets.SetLargeImage(p.imageUrl);
        activity.SetAssets(assets);
    }

    // Start plus end makes Discord draw the elapsed / total progress bar.
    discordpp::ActivityTimestamps timestamps{};
    timestamps.SetStart(static_cast<uint64_t>(p.startMs));
    if (p.durationMs > 0) {
        timestamps.SetEnd(static_cast<uint64_t>(p.startMs + p.durationMs));
    }
    activity.SetTimestamps(timestamps);

    ++g_sendCount;
    g_status = "sent, no reply yet";
    g_client->UpdateRichPresence(std::move(activity), [](discordpp::ClientResult result) {
        ++g_replyCount;
        g_lastFailed = !result.Successful();
        g_status = g_lastFailed ? result.Error() : "ok";
        if (g_lastFailed) LOGE("UpdateRichPresence failed: %s", g_status.c_str());
    });
}

std::string fromUtf8(JNIEnv* env, jbyteArray bytes) {
    if (!bytes) return {};
    const jsize length = env->GetArrayLength(bytes);
    std::string out(static_cast<std::size_t>(length), '\0');
    env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(out.data()));
    return out;
}
}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeStart(JNIEnv*, jclass) {
    if (g_client) return;
    try {
        g_client = std::make_unique<discordpp::Client>();
        g_client->AddLogCallback(
            [](std::string message, discordpp::LoggingSeverity) {
                LOGI("%s", message.c_str());
                remember(message);
            },
            discordpp::LoggingSeverity::Verbose);
        g_client->SetApplicationId(kApplicationId);
        g_hasSent = false;
        g_status = "waiting for a track";
    } catch (...) {
        LOGE("Discord SDK initialization threw an exception");
        g_status = "SDK init failed";
        g_client.reset();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeUpdate(JNIEnv* env, jclass,
        jbyteArray title, jbyteArray imageUrl, jlong positionMs, jlong durationMs,
        jboolean playing) {
    if (!g_client) return;
    const int64_t now = unixNowMs();
    Presence next;
    next.title = fromUtf8(env, title);
    next.imageUrl = fromUtf8(env, imageUrl);
    next.startMs = now - (positionMs > 0 ? static_cast<int64_t>(positionMs) : 0);
    next.durationMs = durationMs > 0 ? static_cast<int64_t>(durationMs) : 0;
    next.playing = playing == JNI_TRUE;
    if (!needsPublish(next, now)) return;
    publish(next);
    g_sent = next;
    g_hasSent = true;
    g_lastPublishMs = now;
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeRunCallbacks(JNIEnv*, jclass) {
    if (g_client) discordpp::RunCallbacks();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_monoplay_app_DiscordBridge_nativeStatus(JNIEnv* env, jclass) {
    std::string report = g_status + "\nsent=" + std::to_string(g_sendCount) +
                         " replies=" + std::to_string(g_replyCount);
    {
        std::lock_guard<std::mutex> lock(g_logMutex);
        for (const auto& line : g_log) report += "\n> " + line;
    }
    return env->NewStringUTF(ascii(report).c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeStop(JNIEnv*, jclass) {
    if (!g_client) return;
    g_client->ClearRichPresence();
    discordpp::RunCallbacks();
    g_client.reset();
    g_hasSent = false;
    g_status = "not started";
}
