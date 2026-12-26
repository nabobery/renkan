# shellcheck shell=sh
# Sets up a shell for Renkan's Gradle, adb and emulator commands. Source it, from any POSIX shell:
#
#   . tools/device/env.sh
#
# JAVA_HOME becomes a JDK 21 that is not from Homebrew, because the daemon's toolchain is 21 and
# Compose desktop packaging rejects Homebrew JDKs. An inherited JAVA_HOME stays when it already is
# one. Otherwise it searches Gradle's provisioned JDKs, then java_home on macOS, and fails with a
# message when it finds none.
#
# ANDROID_HOME is kept when it names an SDK, then taken from sdk.dir in local.properties, then from
# the SDK's default place. The JDK's bin, and the SDK's platform-tools and emulator, move to the front
# of PATH. Nothing fails without an SDK, so JVM and iOS work never needs one.

renkan_jdk_ok() {
    case "$1" in
        '' | /opt/homebrew/* | /usr/local/Cellar/* | /usr/local/opt/* | /home/linuxbrew/*) return 1 ;;
    esac
    [ -x "$1/bin/java" ] || return 1
    "$1/bin/java" -version 2>&1 </dev/null | grep -Eq ' version "21([."]|$)'
}

renkan_find_jdk() {
    # Only called as $(renkan_find_jdk), so this turns globbing on in that subshell alone.
    set +f
    if renkan_jdk_ok "${JAVA_HOME:-}"; then
        printf '%s\n' "$JAVA_HOME"
        return 0
    fi
    for renkan_candidate in "$HOME"/.gradle/jdks/*21*/*/Contents/Home "$HOME"/.gradle/jdks/*21*/Contents/Home \
        "$HOME"/.gradle/jdks/*21*/* "$HOME"/.gradle/jdks/*21*; do
        if renkan_jdk_ok "$renkan_candidate"; then
            printf '%s\n' "$renkan_candidate"
            return 0
        fi
    done
    renkan_tool=${RENKAN_JAVA_HOME_COMMAND:-/usr/libexec/java_home}
    if [ -x "$renkan_tool" ]; then
        renkan_candidate=$("$renkan_tool" -v 21 2>/dev/null </dev/null) || renkan_candidate=
        if renkan_jdk_ok "$renkan_candidate"; then
            printf '%s\n' "$renkan_candidate"
            return 0
        fi
    fi
    return 1
}

renkan_find_sdk() {
    if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/platform-tools" ]; then
        printf '%s\n' "$ANDROID_HOME"
        return 0
    fi
    renkan_top=$(git rev-parse --show-toplevel 2>/dev/null </dev/null) || renkan_top=$PWD
    if [ -f "$renkan_top/local.properties" ]; then
        renkan_dir=$(sed -n 's/^sdk\.dir=//p' "$renkan_top/local.properties" | tail -n 1)
        if [ -n "$renkan_dir" ] && [ -d "$renkan_dir/platform-tools" ]; then
            printf '%s\n' "$renkan_dir"
            return 0
        fi
    fi
    for renkan_dir in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
        if [ -d "$renkan_dir/platform-tools" ]; then
            printf '%s\n' "$renkan_dir"
            return 0
        fi
    done
    return 1
}

renkan_path_first() {
    # Parameter expansion, unlike IFS splitting, keeps a trailing empty entry in every shell and leaves
    # the caller's IFS and globbing alone.
    renkan_rest=${PATH:+$PATH:}
    PATH=$1
    while [ -n "$renkan_rest" ]; do
        renkan_entry=${renkan_rest%%:*}
        renkan_rest=${renkan_rest#*:}
        [ "$renkan_entry" = "$1" ] || PATH=$PATH:$renkan_entry
    done
}

renkan_env() {
    # zsh stops on a glob with no match; sh rules, kept local to this call, keep searching.
    if [ -n "${ZSH_VERSION:-}" ]; then emulate -L sh; fi
    renkan_jdk=$(renkan_find_jdk) || {
        printf '%s\n' "No JDK 21 found. Install a vendor JDK 21 such as Eclipse Temurin, or let Gradle provision one with one online build, then source this file again." >&2
        return 1
    }
    JAVA_HOME=$renkan_jdk
    export JAVA_HOME
    renkan_path_first "$JAVA_HOME/bin"
    if renkan_sdk=$(renkan_find_sdk); then
        ANDROID_HOME=$renkan_sdk
        export ANDROID_HOME
        renkan_path_first "$ANDROID_HOME/emulator"
        renkan_path_first "$ANDROID_HOME/platform-tools"
    fi
    export PATH
}

renkan_env
renkan_env_status=$?
unset -f renkan_jdk_ok renkan_find_jdk renkan_find_sdk renkan_path_first renkan_env
unset renkan_jdk renkan_sdk renkan_top renkan_dir renkan_tool renkan_candidate renkan_rest renkan_entry
if [ "$renkan_env_status" -ne 0 ]; then
    unset renkan_env_status
    # Sourced files return; a file run as a script exits instead.
    # shellcheck disable=SC2317
    return 1 2>/dev/null || exit 1
fi
unset renkan_env_status
