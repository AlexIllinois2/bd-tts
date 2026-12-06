#!/usr/bin/env bash

type=''
apk_path=''
case $1 in
    debug) type='Debug'; apk_path='app/build/outputs/apk/debug' ;;
    *) type='Release'; apk_path='app/build/outputs/apk/release' ;;
esac
echo "build type: $type"
echo "apk path: $apk_path"

cmd="./gradlew assemble${type}"
echo "build command: $cmd"
eval "$cmd"
