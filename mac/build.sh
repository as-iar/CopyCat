#!/bin/sh
# Builds CopyCat.app next to this script. `./build.sh install` also copies it to /Applications and launches it.
set -e
cd "$(dirname "$0")"
APP=CopyCat.app
rm -rf $APP && mkdir -p $APP/Contents/MacOS $APP/Contents/Resources
swiftc -O -parse-as-library CopyCat.swift Notch.swift -o $APP/Contents/MacOS/CopyCat
cp Info.plist $APP/Contents/
cp archivo_black.ttf CopyCat.icns $APP/Contents/Resources/
# macOS refuses notifications to ad-hoc signed apps, so use an Apple Development identity when there is one.
ID=$(security find-identity -v -p codesigning | grep -m1 "Apple Development" | awk '{print $2}')
codesign --force -s "${ID:--}" $APP
if [ "$1" = install ]; then
  pkill -x CopyCat || true
  rm -rf /Applications/$APP && cp -R $APP /Applications/ && open /Applications/$APP
fi
