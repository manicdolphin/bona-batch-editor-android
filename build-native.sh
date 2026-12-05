#!/usr/bin/env bash
set -euo pipefail
# Build inside the runner; no Android tooling is needed on the phone.
ROOT="$PWD"
WORK="$RUNNER_TEMP/bona-native-build"
mkdir -p "$WORK/www" "$ROOT/dist"
cp "$ROOT/bona-native.html" "$WORK/www/index.html"
cd "$WORK"
cat > package.json <<'JSON'
{
  "name": "bona-batch-editor-native",
  "version": "0.1.0",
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
  "android": { "allowMixedContent": false }
}
JSON
npm install --no-audit --no-fund
npx --no-install cap add android
npx --no-install cap sync android
# Install the SDK used by Capacitor 7. The runner already has Android command-line tools.
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-35" "build-tools;35.0.0"
# Set version name and a local launcher icon; no network assets are needed at launch.
python3 - <<'PY'
from pathlib import Path
import re
p=Path('android/app/build.gradle')
s=p.read_text();s,n=re.subn(r'versionName\s+"[^"]*"', 'versionName "0.1.0"',s,count=1);assert n==1;p.write_text(s)
p=Path('android/app/src/main/AndroidManifest.xml')
s=p.read_text();s,n=re.subn(r'android:icon="[^"]*"','android:icon="@drawable/bona_launcher"',s,count=1);assert n==1;s=re.sub(r'android:roundIcon="[^"]*"','android:roundIcon="@drawable/bona_launcher"',s);p.write_text(s)
p=Path('android/app/src/main/res/drawable/bona_launcher.xml');p.parent.mkdir(parents=True,exist_ok=True)
p.write_text('''<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
  <path android:fillColor="#253850" android:pathData="M0,0 L108,0 L108,108 L0,108 Z"/>
  <path android:fillColor="#84D9C1" android:pathData="M18,18 L90,18 L90,90 L18,90 Z"/>
  <path android:fillColor="#172133" android:pathData="M44,38 L75,31 L75,66 C75,73 68,78 61,76 C54,74 55,66 62,62 C65,60 68,60 70,61 L70,43 L49,48 L49,72 C49,80 40,84 34,81 C27,77 30,69 36,66 C39,65 42,65 44,66 Z"/>
</vector>''')
PY
cd android
chmod +x gradlew
./gradlew --no-daemon assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk "$ROOT/dist/Bona_Native_LAB_0.1-debug.apk"
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose --print-certs "$ROOT/dist/Bona_Native_LAB_0.1-debug.apk"
# Validate the actual bundled application rather than merely the output filename.
python3 - "$ROOT" <<'PY'
from pathlib import Path
from zipfile import ZipFile
import sys,hashlib
root=Path(sys.argv[1]);apk=root/'dist/Bona_Native_LAB_0.1-debug.apk'
with ZipFile(apk) as z:
    assert z.read('assets/public/index.html')==(root/'bona-native.html').read_bytes(), 'Bundled HTML differs from input'
(root/'dist/SHA256.txt').write_text(hashlib.sha256(apk.read_bytes()).hexdigest()+'  '+apk.name+'\n')
PY
