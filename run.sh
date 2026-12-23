#!/usr/bin/env bash
# build + start the server with the test hooks enabled
./build.sh && ENABLE_EVAL=1 WEBHOOK_SECRET=${WEBHOOK_SECRET:-whsec_aiopen_r2_test} java -cp out tomato.Main
