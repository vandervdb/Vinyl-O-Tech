#!/usr/bin/env bash
# Bash, not sh: `trap ... ERR` is a bash feature. Under dash, /bin/sh on Debian and Ubuntu,
# the trap line itself fails ("trap: ERR: bad trap") and every Kotlin commit was blocked.
set -euo pipefail

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

# printf rather than echo: bash's echo does not interpret \033 without -e.
say() { printf '%b\n' "$1"; }

trap 'say "${RED}❌ Spotless formatting FAILED! Please check the errors above.${NC}" >&2; exit 1' ERR

say "${BLUE}➕ Spotless pre-commit (Kotlin only on staged files)${NC}"

# 1. The .kt/.kts files staged for this commit.
STAGED_FILES=$(git diff --cached --name-only --diff-filter=ACM | grep -E '\.(kt|kts)$' || true)

if [ -z "$STAGED_FILES" ]; then
  say "${YELLOW}No Kotlin files staged. Skipping Spotless.${NC}"
  exit 0
fi

# 2. A file with both staged and unstaged changes cannot be formatted then re-added without
#    also staging the hunks that were deliberately left out. Stop instead of committing them.
PARTIAL_FILES=$(git diff --name-only -- $STAGED_FILES || true)
if [ -n "$PARTIAL_FILES" ]; then
  say "${RED}❌ These staged Kotlin files also have unstaged changes:${NC}" >&2
  say "$PARTIAL_FILES" >&2
  say "${YELLOW}Stage them fully, or stash the rest (git stash --keep-index), then commit again.${NC}" >&2
  exit 1
fi

say "${BLUE}Staged Kotlin files:${NC}"
say "$STAGED_FILES"

# 3. Format, then re-stage only the files that were staged to begin with.
./gradlew spotlessApply

echo "$STAGED_FILES" | xargs git add

say "${GREEN}✅ Spotless done and staged files updated.${NC}"
