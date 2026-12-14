# How Nova updates reach Colin's phone (no merges)

Colin doesn't merge pull requests for Nova. Nothing here needs a merge or any step from him.

1. Start new work from the build that's on his phone, not from `main`:
   ```
   latest=$(gh api repos/ckwebb2187/Nova-Dashboard/releases/latest --jq .tag_name)
   git fetch origin --tags
   git checkout -B <your-branch> "$latest"
   ```
2. Make the change. Every new feature gets its own on/off switch. Never touch alarms.
3. Push to your `claude/...` branch. GitHub Actions builds it, signs it with the same key,
   and publishes it as the newest "Nova Apex build N" release (N is the run number, which is
   also the versionCode, so it always goes up).
4. Nova checks the latest release every few hours and after he leaves the app, then installs
   it by itself. No pull request is needed. Don't open one unless Colin asks.

Safety checks in `.github/workflows/build.yml`:
- A build that fails is never published.
- Put `[no release]` in a commit message to push work in progress without shipping it.
- A branch that doesn't contain the current latest release tag is built but not published,
  so a build started from an old base can't wipe out earlier features.
