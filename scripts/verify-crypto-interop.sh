#!/usr/bin/env bash
set -euo pipefail

PCBU_DIR="/pcbu-desktop"
WORK_TMP="$(mktemp -d)"
trap 'rm -rf "$WORK_TMP"' EXIT

cat > "$WORK_TMP/gen_vectors.cpp" <<'CPP'
#include <iostream>
#include <string>
#include <vector>
#include "utils/CryptUtils.h"
#include "utils/StringUtils.h"
#include "utils/Utils.h"

int main() {
  const std::string key = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  const std::vector<std::string> payloads = {
      R"({"user":"nankill","program":"sudo","unlockToken":"tok-abc-123"})",
      R"({"unlockToken":"tok-abc-123","passwordKey":"super-random-64-char-password-key-000000000000000000000000000000"})"
  };

  for (const auto &p : payloads) {
    auto ts = Utils::GetCurrentTimeMs();
    auto enc = CryptUtils::EncryptAESPacket({p.begin(), p.end()}, key);
    if (enc.result != PacketCryptResult::OK) {
      std::cerr << "EncryptAESPacket failed\n";
      return 1;
    }
    std::cout << key << "|" << ts << "|" << p << "|" << StringUtils::ToHexString(enc.data) << "\n";
  }
  return 0;
}
CPP

g++ -std=c++23 -DLINUX -I"$PCBU_DIR/common/src" \
  "$WORK_TMP/gen_vectors.cpp" \
  "$PCBU_DIR/common/src/utils/CryptUtils.cpp" \
  "$PCBU_DIR/common/src/utils/StringUtils.cpp" \
  "$PCBU_DIR/common/src/utils/Utils.cpp" \
  -lcrypto -o "$WORK_TMP/gen_vectors"

"$WORK_TMP/gen_vectors" > "$WORK_TMP/vectors.txt"
echo "Generated $(wc -l < "$WORK_TMP/vectors.txt") C++ pcbu-desktop test vectors."

cd /workspace/android
PCBU_CPP_VECTOR_FILE="$WORK_TMP/vectors.txt" gradle :protocol-core:test --rerun-tasks --info
