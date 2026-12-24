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
// (Social SDK 1.10+ on Android). After the user signs in, Client::Connect() is used instead,
// so presence no longer depends on the Discord app running.
namespace {
constexpr int64_t kLyricGapMs = 1000;
constexpr int64_t kWindowMs = 20000;       // at most kWindowSends updates per window
constexpr std::size_t kWindowSends = 5;
constexpr int64_t kSessionRetryMs = 60000;
constexpr uint64_t kApplicationId = 1585383852019552390ULL;
constexpr int64_t kMinPublishGapMs = 2000;
constexpr int64_t kRetryMs = 10000;
constexpr int64_t kRefreshMs = 30000;
constexpr int64_t kSeekThresholdMs = 1500;

struct Presence {
    std::string title;
    std::string imageUrl;
    std::string state;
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

bool g_authBusy = false;
std::deque<int64_t> g_sends;      // publish times inside the rate window
bool g_connected = false;          // token accepted, Connect() called
int64_t g_nextSessionTryMs = 0;
std::string g_refreshToken;        // latest token in use
std::string g_tokenToSave;         // picked up by Java
std::string g_account = "chua dang nhap";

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
    while (!g_sends.empty() && nowMs - g_sends.front() > kWindowMs) g_sends.pop_front();
    if (next.state != g_sent.state && age >= kLyricGapMs && g_sends.size() < kWindowSends) {
        return true;
    }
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
    // Discord wraps details onto a second line but truncates state, so a lyric goes on top.
    const bool lyric = p.state != "Made By THieu";
    activity.SetDetails(fitField(lyric ? p.state : p.title));
    activity.SetState(fitField(lyric ? p.title : p.state));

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
void onToken(discordpp::ClientResult result, std::string access, std::string refresh,
             discordpp::AuthorizationTokenType type, int32_t, std::string) {
    g_authBusy = false;
    if (!g_client) return;
    if (!result.Successful()) {
        g_account = "dang nhap loi: " + result.Error();
        return;
    }
    g_refreshToken = refresh;
    g_tokenToSave = refresh;   // refresh tokens rotate, always store the newest
    g_client->UpdateToken(type, access, [](discordpp::ClientResult r) {
        if (!g_client) return;
        if (!r.Successful()) {
            g_account = "token loi: " + r.Error();
            return;
        }
        if (!g_connected) {
            g_connected = true;
            g_client->Connect();
        }
    });
}

void refreshSession() {
    if (!g_client || g_authBusy || g_refreshToken.empty()) return;
    g_authBusy = true;
    g_account = "dang ket noi";
    g_client->RefreshToken(kApplicationId, g_refreshToken, onToken);
}
}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeLogin(JNIEnv*, jclass) {
    if (!g_client || g_authBusy) return;
    g_authBusy = true;
    g_account = "dang cho cap quyen";
    auto verifier = g_client->CreateAuthorizationCodeVerifier();
    discordpp::AuthorizationArgs args{};
    args.SetClientId(kApplicationId);
    args.SetScopes(discordpp::Client::GetDefaultPresenceScopes());
    args.SetCodeChallenge(verifier.Challenge());
    const std::string secret = verifier.Verifier();
    g_client->Authorize(args, [secret](discordpp::ClientResult result, std::string code,
                                       std::string redirectUri) {
        if (!g_client || !result.Successful()) {
            g_authBusy = false;
            g_account = "dang nhap loi: " + result.Error();
            return;
        }
        g_client->GetToken(kApplicationId, code, secret, redirectUri, onToken);
    });
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_monoplay_app_DiscordBridge_nativeWantsSession(JNIEnv*, jclass) {
    return g_client && !g_connected && !g_authBusy && unixNowMs() >= g_nextSessionTryMs;
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeResumeSession(JNIEnv* env, jclass, jbyteArray token) {
    g_refreshToken = fromUtf8(env, token);
    g_nextSessionTryMs = unixNowMs() + kSessionRetryMs;
    refreshSession();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_monoplay_app_DiscordBridge_nativeTakeRefreshToken(JNIEnv* env, jclass) {
    jstring out = env->NewStringUTF(ascii(g_tokenToSave).c_str());
    g_tokenToSave.clear();
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeLogout(JNIEnv*, jclass) {
    if (g_client) {
        g_client->ClearRichPresence();
        g_client->Disconnect();
        discordpp::RunCallbacks();
        g_client.reset();
    }
    g_refreshToken.clear();
    g_tokenToSave.clear();
    g_authBusy = false;
    g_connected = false;
    g_hasSent = false;
    g_account = "chua dang nhap";
}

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
        g_client->SetStatusChangedCallback([](discordpp::Client::Status status,
                                              discordpp::Client::Error, int32_t) {
            if (status == discordpp::Client::Status::Ready) {
                g_account = "da dang nhap";
                g_hasSent = false;   // publish again over the new connection
            } else if (status == discordpp::Client::Status::Disconnected) {
                g_account = "mat ket noi";
            }
        });
        g_client->SetTokenExpirationCallback([]() { refreshSession(); });
        g_connected = false;
        g_authBusy = false;
        g_nextSessionTryMs = 0;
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
        jbyteArray title, jbyteArray imageUrl, jbyteArray state, jlong positionMs, jlong durationMs,
        jboolean playing) {
    if (!g_client) return;
    const int64_t now = unixNowMs();
    Presence next;
    next.title = fromUtf8(env, title);
    next.imageUrl = fromUtf8(env, imageUrl);
    next.state = fromUtf8(env, state);
    next.startMs = now - (positionMs > 0 ? static_cast<int64_t>(positionMs) : 0);
    next.durationMs = durationMs > 0 ? static_cast<int64_t>(durationMs) : 0;
    next.playing = playing == JNI_TRUE;
    if (!needsPublish(next, now)) return;
    publish(next);
    g_sent = next;
    g_hasSent = true;
    g_lastPublishMs = now;
    g_sends.push_back(now);
}

extern "C" JNIEXPORT void JNICALL
Java_com_monoplay_app_DiscordBridge_nativeRunCallbacks(JNIEnv*, jclass) {
    if (g_client) discordpp::RunCallbacks();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_monoplay_app_DiscordBridge_nativeStatus(JNIEnv* env, jclass) {
    std::string report = g_account + "\n" + g_status + "\nsent=" + std::to_string(g_sendCount) +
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
