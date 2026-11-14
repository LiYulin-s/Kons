/* Runs only as the installed Flatpak app, never via the host Registry.
 * One GDBus connection owns all Requests, the ScreenCast Session and the FD.
 * The independent consumer inherits only that FD. JSONL carries artifacts
 * back over stdout, so the app needs neither host files nor a media socket.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <getopt.h>
#include <inttypes.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>
#include <gio/gio.h>
#include <gio/gunixfdlist.h>

#define APP "uk.yurin.kons.PortalSandboxSmoke"
#define FRONTEND "org.freedesktop.portal.Desktop"
#define ROOT "/org/freedesktop/portal/desktop"
#define REQUEST "org.freedesktop.portal.Request"
#define SESSION "org.freedesktop.portal.Session"
#define SCREENCAST "org.freedesktop.portal.ScreenCast"

struct client {
    GDBusConnection *bus;
    GMainLoop *loop;
    GSubprocess *consumer;
    gchar *sender, *session;
    bool failed, closing_session, child_done, child_ok;
};
struct pending {
    struct client *client;
    gchar *path;
    GVariant *results;
    guint subscription, deadline, code;
    bool received;
};

static void string(const char *text)
{
    putchar('"');
    for (const unsigned char *p = (const unsigned char *)(text ? text : ""); *p; p++) {
        if (*p == '"' || *p == '\\') { putchar('\\'); putchar(*p); }
        else if (*p < 0x20) printf("\\u%04x", *p);
        else putchar(*p);
    }
    putchar('"');
}

static void error(struct client *c, const char *message)
{
    c->failed = true;
    fputs("{\"event\":\"error\",\"component\":\"sandbox-client\",\"message\":", stdout);
    string(message);
    fputs("}\n", stdout);
}

static bool denied(struct client *c, const char *path, const char *stage)
{
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    int result = errno;
    if (fd >= 0) { close(fd); error(c, "An ungranted host path was readable inside the Flatpak"); return false; }
    if (result != ENOENT && result != EACCES && result != EPERM && result != ENOTDIR) {
        error(c, "Host-path denial did not have an expected filesystem isolation error"); return false;
    }
    fputs("{\"event\":\"host-file-denied\",\"stage\":", stdout); string(stage);
    fputs(",\"path\":", stdout); string(path);
    printf(",\"errno\":%d,\"denied\":true}\n", result);
    return true;
}

static bool identity(struct client *c)
{
    GError *failure = NULL;
    GKeyFile *info = g_key_file_new();
    bool ok = false;
    if (!g_key_file_load_from_file(info, "/.flatpak-info", G_KEY_FILE_NONE, &failure)) {
        error(c, failure->message); g_clear_error(&failure); goto finish;
    }
    gchar *name = g_key_file_get_string(info, "Application", "name", NULL);
    gchar *instance = g_key_file_get_string(info, "Instance", "instance-id", NULL);
    gchar *runtime = g_key_file_get_string(info, "Application", "runtime", NULL);
    if (g_strcmp0(name, APP) != 0 || g_strcmp0(g_getenv("FLATPAK_ID"), APP) != 0 || !instance || !*instance ||
        g_strcmp0(runtime, "org.freedesktop.Platform/x86_64/25.08") != 0) {
        error(c, "The client does not have the requested real installed Flatpak identity/runtime");
    } else {
        gsize count = 0;
        gchar **filesystems = g_key_file_get_string_list(info, "Context", "filesystems", &count, NULL);
        for (gsize i = 0; filesystems && i < count; i++) if (filesystems[i][0] != '!') error(c, "The Flatpak has a filesystem grant; sandbox acceptance would be invalid");
        g_strfreev(filesystems);
        gchar **sockets = g_key_file_get_string_list(info, "Context", "sockets", &count, NULL);
        bool wayland = false;
        for (gsize i = 0; sockets && i < count; i++) {
            if (strcmp(sockets[i], "wayland") == 0) wayland = true;
            else if (sockets[i][0] != '!') error(c, "The Flatpak has an unexpected socket grant");
        }
        g_strfreev(sockets);
        gchar **shared = g_key_file_get_string_list(info, "Context", "shared", &count, NULL);
        for (gsize i = 0; shared && i < count; i++) if (shared[i][0] != '!') error(c, "The Flatpak unexpectedly shares a host namespace");
        g_strfreev(shared);
        gchar **devices = g_key_file_get_string_list(info, "Context", "devices", &count, NULL);
        for (gsize i = 0; devices && i < count; i++) if (devices[i][0] != '!') error(c, "The Flatpak has an unnecessary host device grant");
        g_strfreev(devices);
        if (!wayland) error(c, "The manifest's Wayland socket permission is absent");
        if (!c->failed) {
            fputs("{\"event\":\"flatpak-identity\",\"app_id\":\"" APP "\",\"runtime\":", stdout); string(runtime);
            fputs(",\"instance_id\":", stdout); string(instance);
            fputs(",\"host_registry_used\":false,\"filesystem_grants\":[],\"socket_grants\":[\"wayland\"]}\n", stdout);
            ok = true;
        }
    }
    g_free(name); g_free(instance); g_free(runtime);
finish:
    g_key_file_unref(info);
    return ok;
}

static bool socket_denied(struct client *c, const char *path)
{
    struct stat st;
    if (lstat(path, &st) == 0) { error(c, "An ordinary PipeWire socket path is exposed inside the sandbox"); return false; }
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) { error(c, "Could not perform the negative ordinary-media-socket probe"); return false; }
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    if (strlen(path) >= sizeof(address.sun_path)) { close(fd); error(c, "The ordinary PipeWire socket path exceeds AF_UNIX bounds"); return false; }
    memcpy(address.sun_path, path, strlen(path) + 1);
    int result = connect(fd, (struct sockaddr *)&address, sizeof(address));
    int saved = errno;
    close(fd);
    if (result == 0 || (saved != ENOENT && saved != EACCES && saved != EPERM && saved != ENOTDIR)) {
        error(c, "The ordinary media socket was reachable, or its denial was not filesystem isolation"); return false;
    }
    printf("{\"event\":\"ordinary-socket-denied\",\"errno\":%d,\"ordinary_socket_fallback\":false}\n", saved);
    return true;
}

static void response(GDBusConnection *connection, const gchar *sender, const gchar *path,
                     const gchar *interface, const gchar *signal, GVariant *parameters, gpointer data)
{
    struct pending *request = data;
    (void)connection; (void)sender; (void)path; (void)interface; (void)signal;
    if (request->received || !g_variant_is_of_type(parameters, G_VARIANT_TYPE("(ua{sv})"))) {
        error(request->client, "Invalid or duplicate frontend Request.Response");
    } else {
        request->received = true;
        g_variant_get(parameters, "(u@a{sv})", &request->code, &request->results);
    }
    g_main_loop_quit(request->client->loop);
}

static gboolean request_timeout(gpointer data)
{
    struct pending *request = data;
    request->deadline = 0;
    error(request->client, "The real portal request did not complete before its acceptance deadline");
    g_main_loop_quit(request->client->loop);
    return G_SOURCE_REMOVE;
}

static GVariant *request(struct client *c, const char *id, const char *interface, const char *method, GVariant *arguments)
{
    struct pending pending = { .client = c, .path = g_strdup_printf(ROOT "/request/%s/%s", c->sender, id) };
    pending.subscription = g_dbus_connection_signal_subscribe(c->bus, FRONTEND, REQUEST, "Response", pending.path,
        NULL, G_DBUS_SIGNAL_FLAGS_NONE, response, &pending, NULL);
    GError *failure = NULL;
    GVariant *reply = g_dbus_connection_call_sync(c->bus, FRONTEND, ROOT, interface, method, arguments,
        G_VARIANT_TYPE("(o)"), G_DBUS_CALL_FLAGS_NONE, 30000, NULL, &failure);
    bool method_returned = reply != NULL;
    if (!reply) { error(c, failure->message); g_clear_error(&failure); }
    else {
        const gchar *returned;
        g_variant_get(reply, "(&o)", &returned);
        if (strcmp(returned, pending.path) != 0) error(c, "Frontend returned a request path other than the pre-subscribed path");
        g_variant_unref(reply);
    }
    if (!c->failed) {
        fputs("{\"event\":\"request\",\"id\":", stdout); string(id);
        fputs(",\"method\":", stdout); string(method);
        fputs(",\"handle\":", stdout); string(pending.path);
        fputs("}\n", stdout);
        pending.deadline = g_timeout_add_seconds(90, request_timeout, &pending);
        if (!pending.received) g_main_loop_run(c->loop);
        if (!pending.received || pending.code != 0) error(c, "The actual host consent did not produce frontend success");
    }
    if (pending.deadline) g_source_remove(pending.deadline);
    g_dbus_connection_signal_unsubscribe(c->bus, pending.subscription);
    if (c->failed && method_returned) {
        GVariant *closed = g_dbus_connection_call_sync(c->bus, FRONTEND, pending.path, REQUEST, "Close", NULL,
            NULL, G_DBUS_CALL_FLAGS_NONE, 5000, NULL, NULL);
        if (closed) g_variant_unref(closed);
    }
    g_free(pending.path);
    if (c->failed) { g_clear_pointer(&pending.results, g_variant_unref); return NULL; }
    return pending.results;
}

static void options(GVariantBuilder *builder, const char *id)
{
    g_variant_builder_init(builder, G_VARIANT_TYPE_VARDICT);
    g_variant_builder_add(builder, "{sv}", "handle_token", g_variant_new_string(id));
}

static gchar *document(struct client *c, const char *uri, gsize *length)
{
    GFile *file = g_file_new_for_uri(uri);
    gchar *path = g_file_get_path(file);
    gchar *root = g_build_filename(g_get_user_runtime_dir(), "doc", NULL);
    gchar *prefix = g_strconcat(root, "/", NULL);
    gchar *bytes = NULL;
    GError *failure = NULL;
    if (!path || !g_str_has_prefix(path, prefix) || !strchr(path + strlen(prefix), '/')) {
        error(c, "A sandbox portal result was not an exported Documents file URI");
    } else if (!g_file_load_contents(file, NULL, &bytes, length, NULL, &failure)) {
        error(c, failure->message); g_clear_error(&failure);
    } else {
        fputs("{\"event\":\"documents-readable\",\"uri\":", stdout); string(uri);
        fputs(",\"path\":", stdout); string(path);
        printf(",\"bytes\":%zu}\n", *length);
    }
    g_free(path); g_free(root); g_free(prefix); g_object_unref(file);
    return bytes;
}

static bool artifact(struct client *c, const char *name, const char *bytes, gsize length)
{
    if (length == 0 || length > 256 * 1024 * 1024) { error(c, "Actual portal artifact has an invalid byte length"); return false; }
    gchar *base64 = g_base64_encode((const guchar *)bytes, length);
    gchar *sha = g_compute_checksum_for_data(G_CHECKSUM_SHA256, (const guchar *)bytes, length);
    fputs("{\"event\":\"artifact\",\"name\":", stdout); string(name);
    printf(",\"bytes\":%zu,\"sha256\":\"%s\",\"base64\":\"%s\"}\n", length, sha, base64);
    g_free(base64); g_free(sha);
    return true;
}

static void session_closed(GDBusConnection *bus, const gchar *sender, const gchar *path,
                           const gchar *interface, const gchar *signal, GVariant *parameters, gpointer data)
{
    struct client *c = data;
    (void)bus; (void)sender; (void)path; (void)interface; (void)signal; (void)parameters;
    if (!c->closing_session) {
        error(c, "The approved ScreenCast session closed before its sandbox consumer finished");
        if (c->consumer && !c->child_done) g_subprocess_force_exit(c->consumer);
        g_main_loop_quit(c->loop);
    }
}

static void child_done(GObject *object, GAsyncResult *result, gpointer data)
{
    struct client *c = data;
    GError *failure = NULL;
    c->child_ok = g_subprocess_wait_check_finish(G_SUBPROCESS(object), result, &failure);
    c->child_done = true;
    if (!c->child_ok) { error(c, failure->message); g_clear_error(&failure); }
    g_main_loop_quit(c->loop);
}

static bool consume(struct client *c, int fd, guint node, guint64 serial, guint forbidden_node, guint64 forbidden_serial, const char *output)
{
    GSubprocessLauncher *launcher = g_subprocess_launcher_new(G_SUBPROCESS_FLAGS_NONE);
    g_subprocess_launcher_take_fd(launcher, fd, 3);
    gchar *node_arg = g_strdup_printf("--node=%u", node);
    gchar *serial_arg = g_strdup_printf("--serial=%" PRIu64, serial);
    gchar *forbidden_node_arg = g_strdup_printf("--forbidden-node=%u", forbidden_node);
    gchar *forbidden_serial_arg = g_strdup_printf("--forbidden-serial=%" PRIu64, forbidden_serial);
    gchar *output_arg = g_strconcat("--output=", output, NULL);
    const gchar *argv[] = { "/app/bin/portal-restricted-consumer", "--fd=3", node_arg, serial_arg,
        forbidden_node_arg, forbidden_serial_arg, "--frames=8", "--expect-rgb=123456", output_arg, NULL };
    GError *failure = NULL;
    c->consumer = g_subprocess_launcher_spawnv(launcher, argv, &failure);
    g_object_unref(launcher);
    g_free(node_arg); g_free(serial_arg); g_free(forbidden_node_arg); g_free(forbidden_serial_arg); g_free(output_arg);
    if (!c->consumer) { error(c, failure->message); g_clear_error(&failure); return false; }
    g_subprocess_wait_check_async(c->consumer, NULL, child_done, c);
    while (!c->child_done) g_main_loop_run(c->loop);
    return c->child_ok && !c->failed;
}

int main(int argc, char **argv)
{
    struct client c = {0};
    const char *selected = NULL, *unselected = NULL, *expected_sha = NULL, *ordinary_socket = NULL;
    guint64 forbidden_serial = 0;
    guint forbidden_node = UINT32_MAX;
    static const struct option cli[] = {
        {"selected-file", required_argument, NULL, 's'}, {"unselected-file", required_argument, NULL, 'u'},
        {"selected-sha256", required_argument, NULL, 'h'}, {"ordinary-socket", required_argument, NULL, 'p'},
        {"forbidden-node", required_argument, NULL, 'n'}, {"forbidden-serial", required_argument, NULL, 'r'}, {0}
    };
    int opt;
    setvbuf(stdout, NULL, _IOLBF, 0);
    while ((opt = getopt_long(argc, argv, "", cli, NULL)) != -1) {
        if (opt == 's') selected = optarg;
        else if (opt == 'u') unselected = optarg;
        else if (opt == 'h') expected_sha = optarg;
        else if (opt == 'p') ordinary_socket = optarg;
        else if (opt == 'n' || opt == 'r') {
            gchar *end;
            errno = 0;
            guint64 value = g_ascii_strtoull(optarg, &end, 10);
            if (errno || !*optarg || *end || strspn(optarg, "0123456789") != strlen(optarg)) goto usage;
            if (opt == 'n') { if (value >= UINT32_MAX) goto usage; forbidden_node = value; }
            else forbidden_serial = value;
        } else goto usage;
    }
    if (optind != argc || !selected || !unselected || !expected_sha || strlen(expected_sha) != 64 || !ordinary_socket ||
        forbidden_node == UINT32_MAX || !forbidden_serial || !g_path_is_absolute(selected) || !g_path_is_absolute(unselected)) goto usage;
    GVariant *result = NULL;
    gchar *bytes = NULL, *folder = NULL, *output = NULL, *cache = NULL;
    guint session_subscription = 0;
    GError *failure = NULL;
    if (!identity(&c) || !denied(&c, selected, "selected-before-consent") ||
        !denied(&c, unselected, "unselected-before-consent") || !socket_denied(&c, ordinary_socket)) goto cleanup;
    c.bus = g_bus_get_sync(G_BUS_TYPE_SESSION, NULL, &failure);
    if (!c.bus) { error(&c, failure->message); g_clear_error(&failure); goto cleanup; }
    c.loop = g_main_loop_new(NULL, FALSE);
    c.sender = g_strdup(g_dbus_connection_get_unique_name(c.bus) + 1);
    for (char *p = c.sender; *p; p++) if (*p == '.') *p = '_';
    fputs("{\"event\":\"ready\",\"app_id\":\"" APP "\",\"connection\":", stdout);
    string(g_dbus_connection_get_unique_name(c.bus));
    fputs(",\"host_registry_used\":false}\n", stdout);
    GVariantBuilder builder;
    options(&builder, "sandbox_file");
    folder = g_path_get_dirname(selected);
    g_variant_builder_add(&builder, "{sv}", "current_folder", g_variant_new_bytestring(folder));
    g_variant_builder_add(&builder, "{sv}", "multiple", g_variant_new_boolean(FALSE));
    g_variant_builder_add(&builder, "{sv}", "modal", g_variant_new_boolean(TRUE));
    result = request(&c, "sandbox_file", "org.freedesktop.portal.FileChooser", "OpenFile",
        g_variant_new("(ss@a{sv})", "", "Choose only the sandbox verification document", g_variant_builder_end(&builder)));
    if (!result) goto cleanup;
    GVariant *uris = g_variant_lookup_value(result, "uris", G_VARIANT_TYPE_STRING_ARRAY);
    if (!uris || g_variant_n_children(uris) != 1) {
        if (uris) g_variant_unref(uris);
        error(&c, "FileChooser did not return exactly one exported document URI"); goto cleanup;
    }
    const gchar *uri;
    g_variant_get_child(uris, 0, "&s", &uri);
    gsize length;
    bytes = document(&c, uri, &length);
    if (bytes) {
        gchar *sha = g_compute_checksum_for_data(G_CHECKSUM_SHA256, (const guchar *)bytes, length);
        if (strcmp(sha, expected_sha) != 0) error(&c, "Selected Documents bytes differ from the actual host file");
        else printf("{\"event\":\"selected-document\",\"sha256\":\"%s\",\"bytes\":%zu,\"readable\":true}\n", sha, length);
        g_free(sha);
    }
    if (!c.failed) {
        GFile *chosen = g_file_new_for_uri(uri);
        GFile *parent = g_file_get_parent(chosen);
        gchar *unselected_name = g_path_get_basename(unselected);
        GFile *sibling = parent ? g_file_get_child(parent, unselected_name) : NULL;
        gchar *sibling_path = sibling ? g_file_get_path(sibling) : NULL;
        if (!sibling_path) error(&c, "Could not inspect the unselected sibling in the exported Documents directory");
        else denied(&c, sibling_path, "unselected-documents-sibling-after-consent");
        g_free(sibling_path); g_free(unselected_name);
        g_clear_object(&sibling); g_clear_object(&parent); g_object_unref(chosen);
    }
    g_variant_unref(uris);
    g_clear_pointer(&bytes, g_free);
    g_clear_pointer(&result, g_variant_unref);
    if (c.failed || !denied(&c, unselected, "unselected-after-document-consent") ||
        !denied(&c, selected, "selected-original-host-path-after-consent")) goto cleanup;

    options(&builder, "sandbox_screenshot");
    g_variant_builder_add(&builder, "{sv}", "interactive", g_variant_new_boolean(TRUE));
    g_variant_builder_add(&builder, "{sv}", "modal", g_variant_new_boolean(TRUE));
    result = request(&c, "sandbox_screenshot", "org.freedesktop.portal.Screenshot", "Screenshot",
        g_variant_new("(s@a{sv})", "", g_variant_builder_end(&builder)));
    if (!result) goto cleanup;
    if (!g_variant_lookup(result, "uri", "&s", &uri)) { error(&c, "Screenshot did not export a URI"); goto cleanup; }
    bytes = document(&c, uri, &length);
    static const char png[] = { (char)0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n' };
    if (bytes && (length < 24 || memcmp(bytes, png, sizeof(png)) != 0)) error(&c, "The readable exported screenshot is not a PNG");
    if (bytes && !c.failed) artifact(&c, "sandbox-screenshot.png", bytes, length);
    g_clear_pointer(&bytes, g_free);
    g_clear_pointer(&result, g_variant_unref);
    if (c.failed) goto cleanup;

    c.session = g_strdup_printf(ROOT "/session/%s/sandbox_session", c.sender);
    session_subscription = g_dbus_connection_signal_subscribe(c.bus, FRONTEND, SESSION, "Closed", c.session,
        NULL, G_DBUS_SIGNAL_FLAGS_NONE, session_closed, &c, NULL);
    options(&builder, "sandbox_create");
    g_variant_builder_add(&builder, "{sv}", "session_handle_token", g_variant_new_string("sandbox_session"));
    result = request(&c, "sandbox_create", SCREENCAST, "CreateSession", g_variant_new("(@a{sv})", g_variant_builder_end(&builder)));
    if (!result) goto cleanup;
    const gchar *session;
    if (!g_variant_lookup(result, "session_handle", "&s", &session) || strcmp(session, c.session) != 0) {
        error(&c, "CreateSession did not use the pre-subscribed sandbox Session"); goto cleanup;
    }
    g_clear_pointer(&result, g_variant_unref);
    options(&builder, "sandbox_select");
    g_variant_builder_add(&builder, "{sv}", "types", g_variant_new_uint32(2));
    g_variant_builder_add(&builder, "{sv}", "multiple", g_variant_new_boolean(FALSE));
    g_variant_builder_add(&builder, "{sv}", "cursor_mode", g_variant_new_uint32(1));
    g_variant_builder_add(&builder, "{sv}", "persist_mode", g_variant_new_uint32(0));
    result = request(&c, "sandbox_select", SCREENCAST, "SelectSources", g_variant_new("(o@a{sv})", c.session, g_variant_builder_end(&builder)));
    if (!result) goto cleanup;
    g_clear_pointer(&result, g_variant_unref);
    options(&builder, "sandbox_start");
    result = request(&c, "sandbox_start", SCREENCAST, "Start", g_variant_new("(os@a{sv})", c.session, "", g_variant_builder_end(&builder)));
    if (!result) goto cleanup;
    GVariant *streams = g_variant_lookup_value(result, "streams", G_VARIANT_TYPE("a(ua{sv})"));
    if (!streams || g_variant_n_children(streams) != 1) {
        if (streams) g_variant_unref(streams);
        error(&c, "ScreenCast did not return exactly one real approved stream"); goto cleanup;
    }
    guint node;
    guint64 serial = 0;
    GVariant *properties;
    g_variant_get_child(streams, 0, "(u@a{sv})", &node, &properties);
    bool stream_ok = g_variant_lookup(properties, "pipewire-serial", "t", &serial) && serial &&
        serial != forbidden_serial && node != forbidden_node && node != UINT32_MAX;
    g_variant_unref(properties);
    g_variant_unref(streams);
    if (!stream_ok) { error(&c, "Approved stream lacks its distinct server UInt64 serial/node identity"); goto cleanup; }
    printf("{\"event\":\"approved-stream\",\"node_id\":%u,\"serial\":%" PRIu64 ",\"session\":", node, serial);
    string(c.session); fputs("}\n", stdout);
    g_clear_pointer(&result, g_variant_unref);
    GUnixFDList *fds = NULL;
    result = g_dbus_connection_call_with_unix_fd_list_sync(c.bus, FRONTEND, ROOT, SCREENCAST, "OpenPipeWireRemote",
        g_variant_new("(o@a{sv})", c.session, g_variant_new_array(G_VARIANT_TYPE("{sv}"), NULL, 0)),
        G_VARIANT_TYPE("(h)"), G_DBUS_CALL_FLAGS_NONE, 30000, NULL, &fds, NULL, &failure);
    if (!result) { error(&c, failure->message); g_clear_error(&failure); g_clear_object(&fds); goto cleanup; }
    gint index;
    g_variant_get(result, "(h)", &index);
    int fd = fds ? g_unix_fd_list_get(fds, index, &failure) : -1;
    g_clear_object(&fds);
    g_clear_pointer(&result, g_variant_unref);
    if (fd < 0) { error(&c, failure ? failure->message : "No frontend UnixFD was attached"); g_clear_error(&failure); goto cleanup; }
    fputs("{\"event\":\"frontend-remote\",\"origin\":\"OpenPipeWireRemote\",\"ordinary_socket_fallback\":false}\n", stdout);
    cache = g_build_filename(g_get_user_cache_dir(), "portal-sandbox-smoke", NULL);
    if (g_mkdir_with_parents(cache, 0700) < 0) { close(fd); error(&c, "Could not create private app-owned frame storage"); goto cleanup; }
    output = g_build_filename(cache, "sandbox-frame.ppm", NULL);
    if (!consume(&c, fd, node, serial, forbidden_node, forbidden_serial, output)) goto cleanup;
    if (!g_file_get_contents(output, &bytes, &length, &failure)) { error(&c, failure->message); g_clear_error(&failure); goto cleanup; }
    artifact(&c, "sandbox-frame-first.ppm", bytes, length);
    g_clear_pointer(&bytes, g_free);
    gchar *last = g_strconcat(output, ".last.ppm", NULL);
    if (!g_file_get_contents(last, &bytes, &length, &failure)) { error(&c, failure->message); g_clear_error(&failure); }
    else artifact(&c, "sandbox-frame-last.ppm", bytes, length);
    g_free(last);
    if (!c.failed && denied(&c, unselected, "unselected-after-all-consents") && socket_denied(&c, ordinary_socket))
        fputs("{\"event\":\"sandbox-complete\",\"app_id\":\"" APP "\",\"ok\":true,\"host_registry_used\":false}\n", stdout);
cleanup:
    c.closing_session = true;
    if (c.consumer && !c.child_done) {
        g_subprocess_force_exit(c.consumer);
        while (!c.child_done && c.loop) g_main_loop_run(c.loop);
    }
    if (c.bus && c.session) {
        GVariant *closed = g_dbus_connection_call_sync(c.bus, FRONTEND, c.session, SESSION, "Close", NULL,
            NULL, G_DBUS_CALL_FLAGS_NONE, 5000, NULL, &failure);
        if (closed) g_variant_unref(closed);
        else { error(&c, failure->message); g_clear_error(&failure); }
    }
    if (session_subscription) g_dbus_connection_signal_unsubscribe(c.bus, session_subscription);
    g_clear_pointer(&result, g_variant_unref);
    g_clear_pointer(&bytes, g_free);
    g_free(folder); g_free(output); g_free(cache); g_free(c.sender); g_free(c.session);
    g_clear_object(&c.consumer);
    if (c.loop) g_main_loop_unref(c.loop);
    g_clear_object(&c.bus);
    return c.failed ? 2 : 0;
usage:
    fputs("portal-sandbox-client --selected-file=PATH --unselected-file=PATH --selected-sha256=HEX --ordinary-socket=PATH --forbidden-node=N --forbidden-serial=N\n", stderr);
    return 64;
}
