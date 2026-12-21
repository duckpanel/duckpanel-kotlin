# Prefer Homebrew's JDK on Macs with no system Java installation.
if jdk=$(brew --prefix openjdk@21 2>/dev/null) && [ -x "$jdk/bin/java" ]; then
    export JAVA_HOME="$jdk"
fi
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
