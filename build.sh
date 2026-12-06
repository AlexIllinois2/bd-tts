#!/usr/bin/env bash

type=''
apk_path=''
case $1 in
    debug) type='Debug'; apk_path='app/build/outputs/apk/debug/app-debug.apk' ;;
    *) type='Release'; apk_path='app/build/outputs/apk/release/app-release.apk' ;;
esac
echo "build type: $type"
echo "apk path: $apk_path"

cmd="./gradlew assemble${type}"
echo "build command: $cmd"
eval "$cmd"

exit_code=$?
if [ $exit_code -eq 0 ]; then
    echo "apk file：${apk_path}"
fi
