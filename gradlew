#!/bin/sh

set -eu

APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P) || exit 1
WRAPPER_DIR="$APP_HOME/gradle/wrapper"
CLASSPATH="$WRAPPER_DIR/gradle-wrapper.jar"
WRAPPER_URL="https://services.gradle.org/distributions/gradle-8.11.1-wrapper.jar"
WRAPPER_SHA256="2db75c40782f5e8ba1fc278a5574bab070adccb2d21ca5a6e5ed840888448046"

if [ ! -f "$CLASSPATH" ]; then
    mkdir -p "$WRAPPER_DIR"
    TEMP_JAR="$CLASSPATH.tmp.$$"
    trap 'rm -f "$TEMP_JAR"' EXIT HUP INT TERM
    if command -v curl >/dev/null 2>&1; then
        if ! curl --fail --location --silent --show-error "$WRAPPER_URL" -o "$TEMP_JAR"; then
            echo "ERROR: Could not download the official Gradle wrapper JAR. Check network/DNS access." >&2
            exit 1
        fi
    elif command -v wget >/dev/null 2>&1; then
        if ! wget -q "$WRAPPER_URL" -O "$TEMP_JAR"; then
            echo "ERROR: Could not download the official Gradle wrapper JAR. Check network/DNS access." >&2
            exit 1
        fi
    else
        echo "ERROR: gradle-wrapper.jar is missing and neither curl nor wget is installed." >&2
        exit 1
    fi
    if command -v sha256sum >/dev/null 2>&1; then
        ACTUAL_SHA256=$(sha256sum "$TEMP_JAR" | awk '{print $1}')
    elif command -v shasum >/dev/null 2>&1; then
        ACTUAL_SHA256=$(shasum -a 256 "$TEMP_JAR" | awk '{print $1}')
    else
        echo "ERROR: sha256sum or shasum is required to verify the Gradle wrapper." >&2
        exit 1
    fi
    if [ "$ACTUAL_SHA256" != "$WRAPPER_SHA256" ]; then
        echo "ERROR: Gradle wrapper checksum verification failed." >&2
        exit 1
    fi
    mv "$TEMP_JAR" "$CLASSPATH"
    trap - EXIT HUP INT TERM
fi

if [ -n "${JAVA_HOME:-}" ]; then
    JAVACMD="$JAVA_HOME/bin/java"
else
    JAVACMD=java
fi

if [ ! -x "$JAVACMD" ] && ! command -v "$JAVACMD" >/dev/null 2>&1; then
    echo "ERROR: Java was not found. Set JAVA_HOME or add java to PATH." >&2
    exit 1
fi

exec "$JAVACMD" \
    -Dorg.gradle.appname=gradlew \
    -classpath "$CLASSPATH" \
    org.gradle.wrapper.GradleWrapperMain \
    "$@"
