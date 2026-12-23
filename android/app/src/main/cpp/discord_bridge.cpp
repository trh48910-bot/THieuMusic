#define DISCORDPP_IMPLEMENTATION

#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <chrono>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#include "discordpp.h"

#define LOG_TAG "HieuMusicDiscord"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
constexpr uint64_t kApplicationId = 1585383852019552390ULL;
std::unique_ptr<discordpp::Client> g_client;
std::thread g_callbackThread;
std::atomic<bool> g_running{false};
std::atomic<bool> g_ready{false};
std::mutex g_mutex;
std::string g_title, g_artist;
uint64_t g_positionMs = 0, g_durationMs = 0;
bool g_playing = false, g_paused = false;

void publishPresenceLocked() {
    if (!g_client || !g_ready.load()) return;
    if (g_title.empty() || (!g_playing && !g_paused)) {
        g_client->ClearRichPresence();
        return;
    }

    discordpp::Activity activity{};
    activity.SetType(discordpp::ActivityTypes::Listening);
    activity.SetDetails(g_title);
    std::string state = g_artist.empty() ? "HieuMusic" : ("by " + g_artist);
    if (g_paused) state += " · Paused";
    activity.SetState(state);

    if (g_playing) {
        const uint64_t now = static_cast<uint64_t>(
            std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::system_clock::now().time_since_epoch()).count());
        discordpp::ActivityTimestamps timestamps{};
        timestamps.SetStart(now >= g_positionMs ? now - g_positionMs : now);
        activity.SetTimestamps(timestamps);
    }
    g_client->UpdateRichPresence(std::move(activity),
        [](discordpp::ClientResult result) {
            if (!result.Successful()) {
                LOGE("UpdateRichPresence failed: %s", result.Error().c_str());
            }
        });
}

void stopClient() {
    g_running.store(false);
    if (g_callbackThread.joinable()) g_callbackThread.join();
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_client) {
        g_client->ClearRichPresence();
        g_client->Disconnect();
        g_client.reset();
    }
    g_ready.store(false);
}
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeStart(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_client) return;
    try {
        g_client = std::make_unique<discordpp::Client>();
        g_client->SetApplicationId(kApplicationId);
        g_client->SetStatusChangedCallback([](discordpp::Client::Status status,
                                               discordpp::Client::Error error,
                                               int32_t detail) {
            LOGI("Discord status=%d error=%d detail=%d",
                 static_cast<int>(status), static_cast<int>(error), detail);
            if (status == discordpp::Client::Status::Ready) {
                g_ready.store(true);
                std::lock_guard<std::mutex> guard(g_mutex);
                publishPresenceLocked();
            } else {
                g_ready.store(false);
            }
        });
        g_client->Connect();
        g_running.store(true);
        g_callbackThread = std::thread([] {
            while (g_running.load()) {
                discordpp::RunCallbacks();
                std::this_thread::sleep_for(std::chrono::milliseconds(16));
            }
        });
        LOGI("Discord SDK connect requested");
    } catch (...) {
        LOGE("Discord SDK initialization threw an exception");
        g_client.reset();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeUpdate(JNIEnv* env, jclass,
        jstring title, jstring artist, jlong positionMs, jlong durationMs,
        jboolean playing, jboolean paused) {
    auto toString = [env](jstring value) -> std::string {
        if (!value) return {};
        const char* chars = env->GetStringUTFChars(value, nullptr);
        if (!chars) return {};
        std::string result(chars);
        env->ReleaseStringUTFChars(value, chars);
        return result;
    };
    std::lock_guard<std::mutex> lock(g_mutex);
    g_title = toString(title);
    g_artist = toString(artist);
    g_positionMs = positionMs > 0 ? static_cast<uint64_t>(positionMs) : 0;
    g_durationMs = durationMs > 0 ? static_cast<uint64_t>(durationMs) : 0;
    g_playing = playing == JNI_TRUE;
    g_paused = paused == JNI_TRUE;
    publishPresenceLocked();
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeStop(JNIEnv*, jclass) {
    stopClient();
}
