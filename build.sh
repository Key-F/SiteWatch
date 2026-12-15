#!/usr/bin/env bash
# Offline Android SDK build. Run with JDK 17, zip and openssl on PATH.
set -euo pipefail
cd "$(dirname "$0")"
umask 077

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
tools="$sdk/build-tools/35.0.0"
platform="$sdk/platforms/android-35/android.jar"
if [[ ! -r "$platform" || ! -x "$tools/aapt2" ]]; then
    echo 'Укажите ANDROID_HOME с платформой android-35 и Build Tools 35.0.0.' >&2
    exit 1
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi

main=app/src/main
mkdir -p build
work="$(mktemp -d "$PWD/build/apk.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/generated" "$work/classes" "$work/dex"

"$tools/aapt2" compile --dir "$main/res" -o "$work/res.zip"
"$tools/aapt2" link -I "$platform" --manifest "$main/AndroidManifest.xml" \
    --java "$work/generated" -o "$work/base.apk" "$work/res.zip"

sources=()
while IFS= read -r -d '' file; do
    sources+=("$file")
done < <(find "$main/java" "$work/generated" -name '*.java' -print0)
javac -encoding UTF-8 -source 8 -target 8 \
    -bootclasspath "$platform:$tools/core-lambda-stubs.jar" \
    -d "$work/classes" "${sources[@]}"
jar cf "$work/classes.jar" -C "$work/classes" .
"$tools/d8" --release --min-api 26 --lib "$platform" \
    --output "$work/dex" "$work/classes.jar"
zip -q -0 -j "$work/base.apk" "$work/dex"/classes*.dex
"$tools/zipalign" 4 "$work/base.apk" "$work/aligned.apk"

# Keep the local test identity across builds so APK updates preserve user data.
key=.local/debug.p12
pass=.local/debug.pass
if [[ ! -e "$key" && ! -e "$pass" ]]; then
    mkdir -p .local
    openssl rand -hex 32 > "$work/debug.pass"
    keytool -genkeypair -noprompt -storetype PKCS12 -keyalg RSA -keysize 3072 \
        -keystore "$work/debug.p12" -storepass:file "$work/debug.pass" \
        -alias sitewatch -dname "CN=SiteWatch local debug" -validity 10000
    mv "$work/debug.p12" "$work/debug.pass" .local/
elif [[ ! -s "$key" || ! -s "$pass" ]]; then
    echo 'Восстановите оба файла подписи в .local из резервной копии.' >&2
    exit 1
fi
"$tools/apksigner" sign --ks "$key" --ks-pass "file:$pass" \
    --v4-signing-enabled false --out "$work/SiteWatch.apk" "$work/aligned.apk"
"$tools/zipalign" -c 4 "$work/SiteWatch.apk"
"$tools/apksigner" verify --verbose "$work/SiteWatch.apk"
mv -f "$work/SiteWatch.apk" SiteWatch.apk
echo "APK сохранён в $PWD/SiteWatch.apk"
