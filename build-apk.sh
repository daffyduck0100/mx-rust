#!/bin/bash
set -e
cd "$(dirname "$0")"
source ~/workspace/gdevelop/env.sh
# proxy for Java/Gradle from environment (credentials never written to files)
PROXY_HOST=$(python3 -c "import os,urllib.parse as u; print(u.urlparse(os.environ.get('https_proxy','')).hostname or '')")
PROXY_PORT=$(python3 -c "import os,urllib.parse as u; print(u.urlparse(os.environ.get('https_proxy','')).port or '')")
PROXY_USER=$(python3 -c "import os,urllib.parse as u; print(u.urlparse(os.environ.get('https_proxy','')).username or '')")
PROXY_PASS=$(python3 -c "import os,urllib.parse as u; print(u.urlparse(os.environ.get('https_proxy','')).password or '')")
export GRADLE_OPTS="-Djava.net.preferIPv4Stack=true -Dhttps.proxyHost=$PROXY_HOST -Dhttps.proxyPort=$PROXY_PORT -Dhttps.proxyUser=$PROXY_USER -Dhttps.proxyPassword=$PROXY_PASS -Dhttp.proxyHost=$PROXY_HOST -Dhttp.proxyPort=$PROXY_PORT -Dhttp.proxyUser=$PROXY_USER -Dhttp.proxyPassword=$PROXY_PASS"
gradle --no-daemon -q assembleDebug
mkdir -p ~/workspace/your_files
cp app/build/outputs/apk/debug/app-debug.apk ~/workspace/your_files/mx-rust.apk
ls -lh ~/workspace/your_files/mx-rust.apk
sha256sum ~/workspace/your_files/mx-rust.apk
