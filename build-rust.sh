#!/bin/bash
set -e
cd "$(dirname "$0")/rust"
NDK="$HOME/workspace/mx-rust/tools/ndk"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
export PATH="$HOME/.cargo/bin:$PATH"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$BIN/aarch64-linux-android26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$BIN/armv7a-linux-androideabi26-clang"
export CC_aarch64_linux_android="$BIN/aarch64-linux-android26-clang"
export CC_armv7_linux_androideabi="$BIN/armv7a-linux-androideabi26-clang"
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi
cp target/aarch64-linux-android/release/libmxcore.so ../app/src/main/jniLibs/arm64-v8a/
cp target/armv7-linux-androideabi/release/libmxcore.so ../app/src/main/jniLibs/armeabi-v7a/
ls -lh ../app/src/main/jniLibs/*/libmxcore.so
