#!/usr/bin/env bash
# Off-device harness for PillZone, OwnerMessages, and License.
# License keys are generated with the private key outside the repo;
# they are test keys passed in-memory, never written to the repo.
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$HOME/jdk17}"
export PATH="$JAVA_HOME/bin:$PATH"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src/android/content" "$WORK/src/org/json" "$WORK/classes"
cat > "$WORK/src/android/content/Context.java" <<'JAVA'
package android.content;
public class Context {
    public static final int MODE_PRIVATE = 0;
    public SharedPreferences getSharedPreferences(String n, int m) { return null; }
}
JAVA
cat > "$WORK/src/android/content/SharedPreferences.java" <<'JAVA'
package android.content;
public interface SharedPreferences {
    String getString(String k, String d);
    Editor edit();
    interface Editor {
        Editor putString(String k, String v);
        Editor remove(String k);
        void apply();
    }
}
JAVA
cat > "$WORK/src/org/json/JSONObject.java" <<'JAVA'
package org.json;
public class JSONObject {
    public JSONObject put(String k, Object v) { return this; }
    public JSONObject put(String k, boolean v) { return this; }
    public JSONObject put(String k, long v) { return this; }
    public JSONObject put(String k, int v) { return this; }
}
JAVA
NOW="$(date +%s)"
PERPETUAL="$(python3 tools/generate_license.py --kind perpetual --id test-perpetual --issued-at "$NOW")"
SUBSCRIPTION="$(python3 tools/generate_license.py --kind subscription --days 35 --id test-subscription --issued-at "$NOW")"
EXPIRED="$(python3 tools/generate_license.py --kind subscription --days 1 --id test-expired --issued-at $((NOW - 172800)))"
javac -encoding UTF-8 -d "$WORK/classes" \
  "$WORK/src/android/content/Context.java" \
  "$WORK/src/android/content/SharedPreferences.java" \
  "$WORK/src/org/json/JSONObject.java" \
  android/src/app/keelbridge/PillZone.java \
  android/src/app/keelbridge/OwnerMessages.java \
  android/src/app/keelbridge/License.java \
  tests/java/PublicHarness.java
java -cp "$WORK/classes" app.keelbridge.PublicHarness \
  "$PERPETUAL" "$SUBSCRIPTION" "$EXPIRED"
