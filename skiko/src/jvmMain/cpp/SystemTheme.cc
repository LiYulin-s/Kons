#include <jni.h>
#include <dbus/dbus.h>
#include <memory>

namespace {
class BusError {
public:
    DBusError value;
    BusError() { dbus_error_init(&value); }
    ~BusError() { dbus_error_free(&value); }
    BusError(const BusError&) = delete;
    BusError& operator=(const BusError&) = delete;
};

using Connection = std::unique_ptr<DBusConnection, decltype(&dbus_connection_unref)>;
using Message = std::unique_ptr<DBusMessage, decltype(&dbus_message_unref)>;

int readColorScheme(DBusMessage* message) {
    DBusMessageIter value;
    if (!dbus_message_iter_init(message, &value)) return 2;
    while (dbus_message_iter_get_arg_type(&value) == DBUS_TYPE_VARIANT) {
        DBusMessageIter nested;
        dbus_message_iter_recurse(&value, &nested);
        value = nested;
    }
    if (dbus_message_iter_get_arg_type(&value) != DBUS_TYPE_UINT32) return 2;
    dbus_uint32_t scheme = 0;
    dbus_message_iter_get_basic(&value, &scheme);
    switch (scheme) {
        case 1: return 1; // Dark.
        case 2: return 0; // Light.
        default: return 2; // No preference, or an unsupported value.
    }
}
} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_org_jetbrains_skiko_SystemThemeHelper_getCurrentSystemTheme(JNIEnv*, jobject) {
    static const bool threadsReady = dbus_threads_init_default();
    if (!threadsReady) return 2;

    BusError error;
    Connection connection(dbus_bus_get(DBUS_BUS_SESSION, &error.value), dbus_connection_unref);
    if (!connection || dbus_error_is_set(&error.value)) return 2;
    dbus_connection_set_exit_on_disconnect(connection.get(), false);

    Message request(dbus_message_new_method_call(
        "org.freedesktop.portal.Desktop",
        "/org/freedesktop/portal/desktop",
        "org.freedesktop.portal.Settings",
        "Read"), dbus_message_unref);
    if (!request) return 2;
    // The compositor owns frontend startup/readiness. Theme discovery may read
    // an existing frontend, but must not activate one (and its desktop backends).
    dbus_message_set_auto_start(request.get(), false);
    const char* category = "org.freedesktop.appearance";
    const char* key = "color-scheme";
    if (!dbus_message_append_args(request.get(),
            DBUS_TYPE_STRING, &category,
            DBUS_TYPE_STRING, &key,
            DBUS_TYPE_INVALID)) return 2;

    // A missing/unresponsive portal must not stall the compositor indefinitely.
    Message response(dbus_connection_send_with_reply_and_block(
        connection.get(), request.get(), 1000, &error.value), dbus_message_unref);
    if (!response || dbus_error_is_set(&error.value)) return 2;
    return readColorScheme(response.get());
}
