#!/usr/bin/env bash
# 一键构建云屿记账 APK（Git Bash / Linux / macOS）
# 用法：bash tools/build-apk.sh [release|debug]   默认 release（有签名密钥时）
# 工具链优先级：环境变量 JAVA_HOME / ANDROID_HOME > 项目 .tools > .tools/tools.env 指定的本机工具目录 > 常见复用位置
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-release}"

# 可选：本机工具目录（如 .tools/tools.env 写 YUNYU_LOCAL_TOOLS=F:/小游戏/.tools）
if [ -f "$ROOT/.tools/tools.env" ]; then
  # shellcheck disable=SC1091
  . "$ROOT/.tools/tools.env"
fi

pick_tools() {
  for base in "$ROOT/.tools" "$ROOT/../小游戏/.tools" "${YUNYU_LOCAL_TOOLS:-}" "/f/小游戏/.tools" "/f/小游戏/.tools"; do
    [ -n "$base" ] && [ -d "$base" ] && echo "$base"
  done
}

if ! command -v java >/dev/null 2>&1 && [ ! -x "${JAVA_HOME:-/nonexistent}/bin/java" ]; then
  for base in $(pick_tools); do
    LOCAL_JDK="$(ls -d "$base"/jdk21/jdk* 2>/dev/null | head -1)"
    if [ -n "$LOCAL_JDK" ]; then export JAVA_HOME="$LOCAL_JDK"; export PATH="$JAVA_HOME/bin:$PATH"; break; fi
  done
else
  if [ -x "${JAVA_HOME:-/nonexistent}/bin/java" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
fi
if [ -z "${ANDROID_HOME:-}" ] || [ ! -d "$ANDROID_HOME/platforms" ]; then
  for base in $(pick_tools); do
    if [ -d "$base/android-sdk/platforms" ]; then
      export ANDROID_HOME="$(cd "$base/android-sdk" && pwd)"; export ANDROID_SDK_ROOT="$ANDROID_HOME"
      export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
      break
    fi
  done
else
  export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
fi
# Windows 下给 Android Gradle 插件一个 Windows 风格路径（Git Bash 的 /f/... 不被 Java 识别）
if command -v cygpath >/dev/null 2>&1; then
  [ -n "${JAVA_HOME:-}" ] && export JAVA_HOME="$(cygpath -m "$JAVA_HOME")"
  [ -n "${ANDROID_HOME:-}" ] && export ANDROID_HOME="$(cygpath -m "$ANDROID_HOME")" && export ANDROID_SDK_ROOT="$ANDROID_HOME"
fi

if ! command -v java >/dev/null 2>&1 && [ ! -x "${JAVA_HOME:-/nonexistent}/bin/java" ]; then
  echo "缺少 JDK 21：请设置 JAVA_HOME，或把 JDK 放到 .tools/jdk21，或写 .tools/tools.env 指向本机工具目录"; exit 1
fi
if [ ! -d "${ANDROID_HOME:-/nonexistent}/platforms" ]; then
  echo "缺少 Android SDK 35：请设置 ANDROID_HOME，或把 SDK 放到 .tools/android-sdk"; exit 1
fi

cd "$ROOT"
node tools/sync-web.mjs
if [ ! -d "$ROOT/node_modules/@capacitor/android" ]; then
  echo "首次构建：安装 Capacitor 依赖…"
  npm install --no-audit --no-fund
fi
npx cap sync android
cd "$ROOT/android"
chmod +x gradlew 2>/dev/null || true
mkdir -p "$ROOT/dist"
if [ "$MODE" = "release" ] && { [ -f "$ROOT/.tools/yunyu-release.jks" ] || [ -n "${YUNYU_STORE_FILE:-}" ]; }; then
  ./gradlew assembleRelease --console=plain
  cp app/build/outputs/apk/release/app-release.apk "$ROOT/dist/yunyu-ledger.apk"
else
  ./gradlew assembleDebug --console=plain
  cp app/build/outputs/apk/debug/app-debug.apk "$ROOT/dist/yunyu-ledger.apk"
fi
echo "APK 已生成: $ROOT/dist/yunyu-ledger.apk ($MODE, $(du -k "$ROOT/dist/yunyu-ledger.apk" | cut -f1) KB)"
