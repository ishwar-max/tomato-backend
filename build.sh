#!/usr/bin/env bash
# Plain-JDK build (no Maven/Gradle needed). Requires JDK 21+.
set -e
rm -rf out && mkdir out
javac -d out $(find src/main/java src/test/java -name '*.java')
cp -r src/main/resources/* out/
echo "built into ./out"
