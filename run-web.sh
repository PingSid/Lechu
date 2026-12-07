#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"

mkdir -p out
echo "Compiling web server..."
javac -encoding UTF-8 -d out src/web/FileCipher.java src/web/WebServer.java

echo
echo "Starting File Encryption and Decryption at http://localhost:8080"
echo "Press Ctrl+C to stop."
echo
exec java -cp out web.WebServer "$@"
