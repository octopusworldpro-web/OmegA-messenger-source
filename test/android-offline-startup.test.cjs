const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

const activityPath = path.join(
  __dirname, "..", "android", "app", "src", "main", "java",
  "com", "omega", "messenger", "MainActivity.kt"
);
const source = fs.readFileSync(activityPath, "utf8");
const start = source.indexOf("private fun verifyStableReleaseBeforeStart()");
const end = source.indexOf("private fun scheduleStableExpiry(", start);
assert.notEqual(start, -1, "Stable release startup gate must exist");
assert.notEqual(end, -1, "Stable release startup gate must have a clear boundary");

const body = source.slice(start, end);
const runtimeStart = body.indexOf("startMessengerRuntime()");
const networkStart = body.indexOf('MessengerUpdates.latest("stable")');
assert.ok(runtimeStart >= 0, "Stable startup must start the local runtime");
assert.ok(networkStart > runtimeStart,
  "Stable runtime startup must not wait for the remote release-manifest request");
assert.match(body, /stable_locked/,
  "the previously verified Stable lock decision must still be enforced");
assert.match(body, /stable_expiry_at/,
  "cached Stable expiry must still be checked while offline");
assert.match(body, /if \(expired\)\s*\{\s*showStableLockedScreen\(\)/,
  "a newly verified expired Stable release must still lock the app");
assert.match(body, /MessengerUpdates\.latest\("stable"\)/,
  "the remote manifest must still be refreshed and validated");
assert.match(body, /verifyBetaReleaseBeforeStart\(\)/,
  "Beta startup must retain its separate access and expiry verification path");

console.log("Android offline Stable startup regression test passed");
