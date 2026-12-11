#!/usr/bin/env bash
set -euo pipefail
# Build inside the runner; no Android tooling is needed on the phone.
ROOT="$PWD"
WORK="$RUNNER_TEMP/bona-native-build"
case "${1:-}" in
build)
mkdir -p "$WORK/www" "$ROOT/dist"
cp "$ROOT/bona-native.html" "$WORK/www/index.html"
cd "$WORK"
cat > package.json <<'JSON'
{
  "name": "bona-batch-editor-native",
  "version": "0.4.0",
  "private": true,
  "dependencies": {
    "@capacitor/core": "7.4.1",
    "@capacitor/android": "7.4.1"
  },
  "devDependencies": {
    "@capacitor/cli": "7.4.1"
  }
}
JSON
cat > capacitor.config.json <<'JSON'
{
  "appId": "uk.bona.batchmusic.nativelab",
  "appName": "Bona Native LAB",
  "webDir": "www",
  "server": { "androidScheme": "https" },
  "android": { "allowMixedContent": false, "adjustMarginsForEdgeToEdge": "force" }
}
JSON
npm install --no-audit --no-fund
npx --no-install cap add android
npx --no-install cap sync android
# Register our own native folder plugin, no additional third-party native dependency.
JAVA_DIR=android/app/src/main/java/uk/bona/batchmusic/nativelab
mkdir -p "$JAVA_DIR"
cp "$ROOT/BonaFolderPlugin.java" "$JAVA_DIR/BonaFolderPlugin.java"
cat > "$JAVA_DIR/MainActivity.java" <<'JAVA'
package uk.bona.batchmusic.nativelab;
import android.os.Bundle;
import android.graphics.Color;
import androidx.core.view.WindowCompat;
import com.getcapacitor.BridgeActivity;
public class MainActivity extends BridgeActivity {
    @Override public void onCreate(Bundle savedInstanceState) {
        registerPlugin(BonaFolderPlugin.class);
        super.onCreate(savedInstanceState);
        applySystemBars();
    }
    @Override public void onResume() { super.onResume(); applySystemBars(); }
    private void applySystemBars() {
        getWindow().setStatusBarColor(Color.WHITE);
        getWindow().setNavigationBarColor(Color.WHITE);
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView()).setAppearanceLightStatusBars(true);
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView()).setAppearanceLightNavigationBars(true);
    }
}
JAVA
# Install the SDK used by Capacitor 7. The runner already has Android command-line tools.
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-35" "build-tools;35.0.0"
# Set version name and a local launcher icon; no network assets are needed at launch.
python3 - <<'PY'
from pathlib import Path
import re
p=Path('android/app/build.gradle')
s=p.read_text();s,n=re.subn(r'versionName\s+"[^"]*"', 'versionName "0.4.0"',s,count=1);assert n==1
s,n=re.subn(r'versionCode\s+\d+', 'versionCode 4',s,count=1);assert n==1;p.write_text(s)
p=Path('android/app/src/main/AndroidManifest.xml')
s=p.read_text();s,n=re.subn(r'android:icon="[^"]*"','android:icon="@drawable/bona_launcher"',s,count=1);assert n==1;s=re.sub(r'android:roundIcon="[^"]*"','android:roundIcon="@drawable/bona_launcher"',s)
# Remove INTERNET from the main manifest and block a library from reintroducing it.
if 'xmlns:tools=' not in s:
    s=s.replace('<manifest', '<manifest xmlns:tools="http://schemas.android.com/tools"',1)
s,n=re.subn(r'<uses-permission\s+android:name="android\.permission\.INTERNET"\s*/>', '<uses-permission android:name="android.permission.INTERNET" tools:node="remove" />',s)
if not n:
    s=s.replace('</manifest>', '<uses-permission android:name="android.permission.INTERNET" tools:node="remove" />\n</manifest>')
p.write_text(s)
p=Path('android/app/src/main/res/drawable/bona_launcher.xml');p.parent.mkdir(parents=True,exist_ok=True)
p.write_text('''<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
  <path android:fillColor="#253850" android:pathData="M0,0 L108,0 L108,108 L0,108 Z"/>
  <path android:fillColor="#84D9C1" android:pathData="M18,18 L90,18 L90,90 L18,90 Z"/>
  <path android:fillColor="#172133" android:pathData="M44,38 L75,31 L75,66 C75,73 68,78 61,76 C54,74 55,66 62,62 C65,60 68,60 70,61 L70,43 L49,48 L49,72 C49,80 40,84 34,81 C27,77 30,69 36,66 C39,65 42,65 44,66 Z"/>
</vector>''')
PY
cd android
chmod +x gradlew
./gradlew --no-daemon assembleRelease
;;
sign)
# Require the permanent release key. Never fall back to debug signing.
: "${BONA_KEYSTORE_BASE64:?Missing BONA_KEYSTORE_BASE64 repository secret}"
: "${BONA_KEYSTORE_PASSWORD:?Missing BONA_KEYSTORE_PASSWORD repository secret}"
umask 077
KEYSTORE=$(mktemp "$RUNNER_TEMP/bona-signing.XXXXXX")
trap 'rm -f "$KEYSTORE"' EXIT
printf '%s' "$BONA_KEYSTORE_BASE64" | base64 --decode > "$KEYSTORE"
unset BONA_KEYSTORE_BASE64
keytool -list -storetype PKCS12 -keystore "$KEYSTORE" -storepass:env BONA_KEYSTORE_PASSWORD -alias bona-release >/dev/null
cd "$WORK/android"
TOOLS="$ANDROID_HOME/build-tools/35.0.0"
UNSIGNED="$PWD/app/build/outputs/apk/release/app-release-unsigned.apk"
ALIGNED="$WORK/bona-aligned.apk"
APK="$ROOT/dist/Bona_Native_LAB_0.4.0.apk"
"$TOOLS/zipalign" -P 16 -f 4 "$UNSIGNED" "$ALIGNED"
"$TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-type PKCS12 --ks-key-alias bona-release --ks-pass env:BONA_KEYSTORE_PASSWORD --key-pass env:BONA_KEYSTORE_PASSWORD --out "$APK" "$ALIGNED"
unset BONA_KEYSTORE_PASSWORD
"$TOOLS/zipalign" -c -P 16 4 "$APK"
"$TOOLS/apksigner" verify --verbose --print-certs "$APK" | tee "$ROOT/dist/CERTIFICATE.txt"
"$TOOLS/aapt" dump badging "$APK" > "$WORK/badging.txt"
"$TOOLS/aapt" dump permissions "$APK" > "$WORK/permissions.txt"
# Validate the actual APK and fail closed if a release invariant changes.
python3 - "$ROOT" "$WORK" <<'PY2'
from pathlib import Path
from zipfile import ZipFile
import sys,hashlib
root,work=map(Path,sys.argv[1:]);apk=root/'dist/Bona_Native_LAB_0.4.0.apk'
with ZipFile(apk) as z:
    assert z.testzip() is None, 'APK archive is damaged'
    assert z.read('assets/public/index.html')==(root/'bona-native.html').read_bytes(), 'Bundled HTML differs from input'
badging=(work/'badging.txt').read_text(); permissions=(work/'permissions.txt').read_text()
assert "name='uk.bona.batchmusic.nativelab'" in badging
assert "versionCode='4'" in badging and "versionName='0.4.0'" in badging
assert 'application-debuggable' not in badging, 'Unexpected debug build'
for permission in ['INTERNET','MANAGE_EXTERNAL_STORAGE','READ_EXTERNAL_STORAGE','WRITE_EXTERNAL_STORAGE','READ_MEDIA_AUDIO','READ_MEDIA_IMAGES','READ_MEDIA_VIDEO','ACCESS_FINE_LOCATION','ACCESS_COARSE_LOCATION','CAMERA','RECORD_AUDIO']:
    assert 'android.permission.'+permission not in permissions, 'Unexpected permission: '+permission
with ZipFile(apk) as z:
    assert any(b'Luk/bona/batchmusic/nativelab/BonaFolderPlugin;' in z.read(n) for n in z.namelist() if n.startswith('classes') and n.endswith('.dex')), 'Native folder plugin missing from APK'
assert 'CN=Android Debug' not in (root/'dist/CERTIFICATE.txt').read_text(), 'Debug signer detected'
(root/'dist/SHA256.txt').write_text(hashlib.sha256(apk.read_bytes()).hexdigest()+'  '+apk.name+'\n')
(root/'dist/PERMISSIONS.txt').write_text(permissions)
PY2
;;
*) echo 'Usage: bash build-native.sh build|sign' >&2; exit 2;;
esac
