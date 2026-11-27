# POSIX sh helper sourced by bin/kons-shell before exec "$JAVACMD" "$@".
#
# Resolves a valid OpenJDK AOTCache for the current JVM, classpath, JVM flags,
# and CPU features. When the bundled archive ($APP_HOME/lib/kons-shell.aot) is
# absent or invalidated (for example after a JDK upgrade or custom heap flags),
# retrains automatically into ${XDG_CACHE_HOME:-$HOME/.cache}/Kons/<hash>/.

_kons_aot_compute_hash() {
    _real_java=$(readlink -f "$JAVACMD" 2>/dev/null || command -v "$JAVACMD" 2>/dev/null || printf '%s' "$JAVACMD")
    _java_bin_dir=$(dirname "$_real_java")
    _java_root=$(dirname "$_java_bin_dir")
    {
        printf 'kons-aot-v1\n'
        printf 'java=%s\n' "$_real_java"
        stat -c 'java-stat=%s:%Y' "$_real_java" 2>/dev/null || true
        if [ -r "$_java_root/lib/server/libjvm.so" ]; then
            stat -c 'libjvm=%s:%Y' "$_java_root/lib/server/libjvm.so" 2>/dev/null || true
        fi
        if [ -r "$_java_root/release" ]; then
            cat "$_java_root/release"
        fi
        printf 'opts=%s\n' "$DEFAULT_JVM_OPTS $JAVA_OPTS $KONS_SHELL_OPTS"
        if [ -r /proc/cpuinfo ]; then
            grep -m1 '^flags' /proc/cpuinfo 2>/dev/null || true
        fi
        (
            IFS=:
            set -f
            # shellcheck disable=SC2086
            set -- $CLASSPATH
            stat -c 'cp=%n:%s:%Y' "$@" 2>/dev/null || printf 'cp=%s\n' "$CLASSPATH"
        )
    } | sha256sum | cut -c1-16
}

_kons_aot_run_with_mode() {
    _mode="$1"
    _extra1="$2"
    _extra2="$3"
    shift 3
    _seen_main=0
    _count=$#
    _idx=0
    while [ "$_idx" -lt "$_count" ]; do
        _arg="$1"
        shift
        if [ "$_seen_main" -eq 0 ]; then
            set -- "$@" "$_arg"
            if [ "$_arg" = "uk.yurin.kons.MainKt" ]; then
                _seen_main=1
            fi
        fi
        _idx=$((_idx + 1))
    done
    if [ -n "$_extra2" ]; then
        "$JAVACMD" "$_extra1" "$_extra2" "$@" "$_mode"
    else
        "$JAVACMD" "$_extra1" "$@" "$_mode"
    fi
}

_kons_aot_prune_stale() {
    for _dir in "$KONS_AOT_CACHE_ROOT"/[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]; do
        [ -d "$_dir" ] || continue
        [ "$_dir" = "$KONS_AOT_ENTRY_DIR" ] && continue
        if [ -f "$_dir/kons-shell.aot" ] || [ -f "$_dir/bundled.ok" ] || [ -f "$_dir/bundled.bad" ] || [ -f "$_dir/train.lock" ]; then
            rm -rf "$_dir" 2>/dev/null || true
        fi
    done
}

_kons_aot_do_train() {
    _has_drm=0
    for _drm_node in /dev/dri/renderD*; do
        if [ -e "$_drm_node" ]; then
            _has_drm=1
            break
        fi
    done
    if [ "$_has_drm" -eq 0 ]; then
        return 1
    fi

    _train_home=$(mktemp -d "${TMPDIR:-/tmp}/kons-aot-train-XXXXXX") || return 1
    _tmp_aot="$KONS_AOT_ENTRY_DIR/kons-shell.aot.tmp.$$"
    trap 'rm -rf "$_train_home" "$_tmp_aot" "$_tmp_aot.config"' EXIT HUP INT TERM
    mkdir -p "$_train_home/config" "$_train_home/data" "$_train_home/cache" "$_train_home/state" "$_train_home/runtime" || return 1
    chmod 700 "$_train_home/runtime" || return 1

    if (
        unset DISPLAY WAYLAND_DISPLAY WAYLAND_SOCKET \
            DBUS_SESSION_BUS_ADDRESS DBUS_SESSION_BUS_PID \
            DBUS_STARTER_ADDRESS DBUS_STARTER_BUS_TYPE \
            KONS_PLUGIN_DIRS KONS_SHELL_PREVIEW KONS_SESSION_READY_FILE \
            KONS_DISABLE_AOT_CACHE KONS_AOT_RETRAIN JAVA_TOOL_OPTIONS _JAVA_OPTIONS
        export WLR_BACKENDS=headless
        export WLR_HEADLESS_OUTPUTS=1
        export WLR_RENDERER=gles2
        export XDG_CONFIG_HOME="$_train_home/config"
        export XDG_DATA_HOME="$_train_home/data"
        export XDG_CACHE_HOME="$_train_home/cache"
        export XDG_STATE_HOME="$_train_home/state"
        export XDG_RUNTIME_DIR="$_train_home/runtime"
        _kons_aot_run_with_mode "--aot-train" "-XX:AOTCacheOutput=$_tmp_aot" "" "$@"
    ) >"$KONS_AOT_ENTRY_DIR/train.log" 2>&1 && [ -s "$_tmp_aot" ]; then
        mv -f "$_tmp_aot" "$KONS_AOT_USER_FILE"
        rm -f "$_tmp_aot.config" "$KONS_AOT_ENTRY_DIR/train.failed"
        _kons_aot_prune_stale
        return 0
    fi

    rm -f "$_tmp_aot" "$_tmp_aot.config"
    : >"$KONS_AOT_ENTRY_DIR/train.failed"
    return 1
}

_kons_aot_train_locked() {
    mkdir -p "$KONS_AOT_ENTRY_DIR" 2>/dev/null || return 1
    if command -v flock >/dev/null 2>&1; then
        (
            flock -n 9 || exit 0
            [ -s "$KONS_AOT_USER_FILE" ] && exit 0
            _kons_aot_do_train "$@"
        ) 9>"$KONS_AOT_ENTRY_DIR/train.lock"
    else
        [ -s "$KONS_AOT_USER_FILE" ] && return 0
        _kons_aot_do_train "$@"
    fi
}

_kons_aot_selected=""
if [ -z "${KONS_DISABLE_AOT_CACHE:-}" ] && [ "${KONS_AOT_SKIP:-0}" != "1" ]; then
    case " $DEFAULT_JVM_OPTS $JAVA_OPTS $KONS_SHELL_OPTS " in
        *"-XX:AOTCache"*|*"-XX:AOTCacheOutput"*|*"-XX:AOTMode=off"*|*"-XX:AOTMode=record"*|*"-XX:AOTMode=create"*) ;;
        *)
            KONS_AOT_CACHE_ROOT="${XDG_CACHE_HOME:-$HOME/.cache}/Kons"
            KONS_AOT_BUNDLED_FILE="$APP_HOME/lib/kons-shell.aot"
            if command -v sha256sum >/dev/null 2>&1 && [ -n "${HOME:-}${XDG_CACHE_HOME:-}" ]; then
                KONS_AOT_HASH=$(_kons_aot_compute_hash)
                KONS_AOT_ENTRY_DIR="$KONS_AOT_CACHE_ROOT/$KONS_AOT_HASH"
                KONS_AOT_USER_FILE="$KONS_AOT_ENTRY_DIR/kons-shell.aot"

                if [ -s "$KONS_AOT_USER_FILE" ]; then
                    _kons_aot_selected="$KONS_AOT_USER_FILE"
                elif [ -s "$KONS_AOT_BUNDLED_FILE" ] && [ ! -f "$KONS_AOT_ENTRY_DIR/bundled.bad" ]; then
                    if [ -f "$KONS_AOT_ENTRY_DIR/bundled.ok" ]; then
                        _kons_aot_selected="$KONS_AOT_BUNDLED_FILE"
                    elif _kons_aot_run_with_mode "--help" "-XX:AOTCache=$KONS_AOT_BUNDLED_FILE" "-Xlog:aot=info" "$@" 2>&1 \
                        | grep -Fq 'Using AOT-linked classes: true'; then
                        mkdir -p "$KONS_AOT_ENTRY_DIR" 2>/dev/null && : >"$KONS_AOT_ENTRY_DIR/bundled.ok" 2>/dev/null || true
                        _kons_aot_selected="$KONS_AOT_BUNDLED_FILE"
                    else
                        mkdir -p "$KONS_AOT_ENTRY_DIR" 2>/dev/null && : >"$KONS_AOT_ENTRY_DIR/bundled.bad" 2>/dev/null || true
                    fi
                fi

                if [ -z "$_kons_aot_selected" ]; then
                    _retrain_mode="${KONS_AOT_RETRAIN:-async}"
                    if [ "$_retrain_mode" = "sync" ]; then
                        if _kons_aot_train_locked "$@" && [ -s "$KONS_AOT_USER_FILE" ]; then
                            _kons_aot_selected="$KONS_AOT_USER_FILE"
                        fi
                    elif [ "$_retrain_mode" = "async" ] && [ "${KONS_AOT_ALLOW_RETRAIN:-0}" = "1" ] && [ ! -f "$KONS_AOT_ENTRY_DIR/train.failed" ]; then
                        ( _kons_aot_train_locked "$@" ) </dev/null >/dev/null 2>&1 &
                    fi
                fi
            elif [ -s "$KONS_AOT_BUNDLED_FILE" ]; then
                _kons_aot_selected="$KONS_AOT_BUNDLED_FILE"
            fi
            ;;
    esac
fi

if [ -n "$_kons_aot_selected" ]; then
    set -- "-XX:AOTCache=$_kons_aot_selected" "$@"
fi
