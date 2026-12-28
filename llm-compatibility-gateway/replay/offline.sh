#!/bin/sh
set -eu
# Run from the gateway root after npm ci. No HTTP traffic leaves loopback.
npm test
npm run build
node --test tests/runtime-http.test.mjs
node replay/baseline.mjs
cargo build --manifest-path native/Cargo.toml --release --locked --features compare
cp native/target/release/libgateway_native.so native/gateway.node
cp native/gateway.node native/compare.node
node replay/compare.mjs tool-parser
node replay/compare.mjs symphony
cargo build --manifest-path native/Cargo.toml --release --locked
cp native/target/release/libgateway_native.so native/gateway.node
node replay/check.mjs
node replay/http.mjs
