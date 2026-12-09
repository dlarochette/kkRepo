#!/usr/bin/env bash
#
# Checks that the fork's stacked PR branches sit on the current upstream trunk.
#
# Run it at the start of any review round, before touching code: diagnosing a failure against a
# branch that is five commits behind trunk wastes the round (an already-fixed flake looks like a
# regression, and a migration version that upstream has since taken looks free).
#
# It answers three questions per branch:
#   1. how far behind upstream/main it is, and whether it still merges cleanly;
#   2. which Flyway versions the branch introduces, and whether any of them collide with a version
#      upstream (or another branch) already owns;
#   3. whether the working tree is dirty, which would make any build non-reproducible.
#
# Exit status: 0 when nothing needs action, 1 when a branch is behind, conflicting, reusing a
# version or dirty.
#
# Usage:
#   scripts/kkrepo-pr-sync-check.sh                 # the four stacked branches
#   BRANCHES="feat/a feat/b" scripts/kkrepo-pr-sync-check.sh
#   scripts/kkrepo-pr-sync-check.sh --no-fetch      # use the refs already fetched
#
set -u

UPSTREAM=${UPSTREAM:-upstream}
UPSTREAM_BRANCH=${UPSTREAM_BRANCH:-main}
DEFAULT_BRANCHES="origin/feat/multi-repo-staging origin/feat/openvsx-repository origin/feat/arch-repository origin/feat/winget-repository"
BRANCHES=${BRANCHES:-$DEFAULT_BRANCHES}
FETCH=1
for argument in "$@"; do
  case "$argument" in
    --no-fetch) FETCH=0 ;;
    -h|--help) sed -n '2,26p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $argument" >&2; exit 2 ;;
  esac
done

cd "$(git rev-parse --show-toplevel)" || exit 2
status=0
problem() { printf '  !! %s\n' "$1"; status=1; }

if [ "$FETCH" -eq 1 ]; then
  if ! git fetch "$UPSTREAM" "$UPSTREAM_BRANCH" --quiet; then
    echo "cannot fetch $UPSTREAM/$UPSTREAM_BRANCH" >&2
    exit 2
  fi
  # The PR heads live on the fork; tracking refs, not local branches, are what reviewers see.
  git fetch origin --quiet || { echo "cannot fetch origin" >&2; exit 2; }
fi
trunk=$(git rev-parse "$UPSTREAM/$UPSTREAM_BRANCH") || { echo "no $UPSTREAM/$UPSTREAM_BRANCH" >&2; exit 2; }
echo "trunk $UPSTREAM/$UPSTREAM_BRANCH = $(git rev-parse --short "$trunk") $(git log -1 --format=%s "$trunk")"
echo

trunk_versions=$(for file in $(git ls-tree -r --name-only "$trunk" -- 'persistence-mysql/src/main/resources/db/migration/mysql' 'persistence-postgresql/src/main/resources/db/migration/postgresql'); do
  basename "$file" | sed -n 's/^V\([0-9][0-9]*\)__.*/\1/p'
done | sort -un | tr '\n' ' ')
echo "highest upstream Flyway version: $(echo "$trunk_versions" | tail -1)"
echo

declared_versions=""
for branch in $BRANCHES; do
  if ! git rev-parse --verify --quiet "$branch" >/dev/null; then
    printf '%-30s %s\n' "$branch" "missing locally"
    problem "branch $branch does not exist"
    continue
  fi
  head=$(git rev-parse --short "$branch")
  label=${branch#origin/}
  base=$(git merge-base "$trunk" "$branch")
  behind=$(git rev-list --count "$base..$trunk")
  ahead=$(git rev-list --count "$trunk..$branch")
  printf '%-28s %s  behind %-3s ahead %-4s' "$label" "$head" "$behind" "$ahead"

  if [ "$behind" -eq 0 ]; then
    printf 'on trunk  '
  elif git merge-tree --write-tree "$trunk" "$branch" >/dev/null 2>&1; then
    printf 'MERGES    '
    problem "$branch is $behind commit(s) behind trunk; merge it before reviewing or testing"
  else
    printf 'CONFLICT  '
    # Force the C locale so the conflict paths can be parsed whatever the user's locale is.
    files=$(LC_ALL=C git merge-tree --write-tree "$trunk" "$branch" 2>/dev/null \
      | sed -n 's/.*Merge conflict in //p' | sort -u)
    shown=$(printf '%s\n' "$files" | head -6 | paste -sd, -)
    total=$(printf '%s\n' "$files" | grep -c .)
    if [ "$total" -gt 6 ]; then
      shown="$shown (+$((total - 6)) more)"
    fi
    problem "$branch conflicts with trunk${shown:+: $shown}"
  fi

  versions=$(for file in $(git diff --name-only "$base..$branch" -- 'persistence-mysql/src/main/resources/db/migration/mysql/V*.sql' 'persistence-postgresql/src/main/resources/db/migration/postgresql/V*.sql'); do
    basename "$file" | sed -n 's/^V\([0-9][0-9]*\)__.*/\1/p'
  done | sort -un | tr '\n' ' ')
  collisions=""
  if [ -n "$versions" ]; then
    for version in $versions; do
      case " $trunk_versions " in *" $version "*) collisions="$collisions $version" ;; esac
    done
  fi
  if [ -n "$collisions" ]; then
    printf 'V: %-14s ' "${versions:-none}"
    problem "$branch reuses upstream Flyway version(s):$collisions"
  else
    printf 'V: %s\n' "${versions:-none}"
  fi
  declared_versions="$declared_versions$branch:$versions
"
done

# Versions introduced by more than one branch: expected for stacked PRs, a red flag otherwise.
duplicates=$(printf '%s' "$declared_versions" | awk -F: 'NF==2 {n=split($2,v," "); for(i=1;i<=n;i++) if(v[i]!="") print v[i]" "$1}' \
  | sort | awk '{v[$1]=v[$1]" "$2; c[$1]++} END {for (k in c) if (c[k]>1) printf "V%s:%s; ", k, v[k]}')
if [ -n "$duplicates" ]; then
  echo
  echo "note: versions declared by several branches (fine for stacked PRs, check before merging):"
  echo "  $duplicates"
fi

echo
dirty=$(git status --porcelain | wc -l)
if [ "$dirty" -ne 0 ]; then
  echo "warning: working tree has $dirty uncommitted path(s); a build from it is not reproducible"
else
  echo "working tree clean"
fi

if [ "$status" -eq 0 ]; then
  echo "OK: every branch is on trunk, merges cleanly and owns unique Flyway versions."
fi
exit "$status"
