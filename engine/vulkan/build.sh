#!/bin/bash
# llama.cpp の GPU 用の部品（libggml-vulkan.so）を作り、engine/src/main/jniLibs に置く。
# 配布元の Android 版には入っていないので、同じ版のソースから作る。ふだんのビルドでは要らない。
# 要るもの: Windows の Git Bash、Visual Studio 2022 の C++ と CMake、Ninja。取得: NDK r29（834MB）とソース（約60MB）
# 使い方: build.sh <作業フォルダー>（空き約5GB。パスが長いと失敗することがある）
set -e
V=b13792
OUT="$(cd "$(dirname "$0")/.." && pwd)/src/main/jniLibs/arm64-v8a"
mkdir -p "$1" && cd "$1"
W=$(cygpath -m "$PWD")
if [ ! -d ndk/android-ndk-r29 ]; then
  curl -fL -o ndk.zip https://dl.google.com/android/repository/android-ndk-r29-windows.zip
  echo "ab3bb30fbb9e6903666d60c55d11e78b04e07472  ndk.zip" | sha1sum -c
  mkdir -p ndk; /c/Windows/System32/tar.exe -xf ndk.zip -C ndk; rm ndk.zip
fi
get() {
  [ -f "src/$1.done" ] && return
  mkdir -p "src/$1"; curl -fsL "https://codeload.github.com/$2/tar.gz/$3" | tar -xz --strip-components=1 -C "src/$1"; touch "src/$1.done"
}
get llama ggml-org/llama.cpp refs/tags/$V
get vkh KhronosGroup/Vulkan-Headers refs/tags/v1.4.330
get shaderc google/shaderc refs/tags/v2026.4
# shaderc の DEPS に書かれた版
get shaderc/third_party/glslang KhronosGroup/glslang e1b562a8bed273a02f30b59b66a5d499793cede5
get shaderc/third_party/spirv-headers KhronosGroup/SPIRV-Headers 04fd3caa1e8267e4d95c806cad901181728e1006
get shaderc/third_party/spirv-tools KhronosGroup/SPIRV-Tools ef96ed763b43b59b33b31b362f09a02b729fa1c9
N=$W/ndk/android-ndk-r29
L=$N/toolchains/llvm/prebuilt/windows-x86_64
VS="${VS:-C:\\Program Files (x86)\\Microsoft Visual Studio\\2022\\BuildTools}"
# file-prefix-map は、PC のフォルダー名を部品に残さないため。並列数を上げると、PC のメモリを使い切ることがある
{
  echo '@echo off'
  echo 'set CMAKE_BUILD_PARALLEL_LEVEL=3'
  echo "call \"$VS\\VC\\Auxiliary\\Build\\vcvars64.bat\" >nul"
  echo "set PATH=$VS\\Common7\\IDE\\CommonExtensions\\Microsoft\\CMake\\CMake\\bin;%PATH%"
  echo "cmake -G Ninja -S $W/src/llama -B $W/b -DCMAKE_TOOLCHAIN_FILE=$N/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS=-ffile-prefix-map=$W/= -DCMAKE_CXX_FLAGS=-ffile-prefix-map=$W/= -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=ON -DGGML_OPENMP=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_UI=OFF -DGGML_VULKAN=ON -DGGML_VULKAN_SHADERC_SOURCE_DIR=$W/src/shaderc -DVulkan_INCLUDE_DIR=$W/src/vkh/include -DVulkan_LIBRARY=$L/sysroot/usr/lib/aarch64-linux-android/28/libvulkan.so || exit /b 1"
  echo "cmake --build $W/b --target ggml-vulkan -j 3"
} | sed 's/$/\r/' > run.bat
cmd //c "$(cygpath -w "$PWD/run.bat")"
"$L/bin/llvm-strip" -o "$OUT/libggml-vulkan.so" b/bin/libggml-vulkan.so
ls -l "$OUT/libggml-vulkan.so"
