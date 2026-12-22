"use strict";

const assert = require("node:assert/strict");
const { createCookieJar } = require("../dist/index.js");

async function main() {
  const first = createCookieJar();
  const second = createCookieJar();
  assert.notEqual(first, second);

  first.setCookieSync("c_user=111111; Domain=.facebook.com; Path=/; Secure", "https://www.facebook.com/");
  first.setCookieSync("xs=first-session; Domain=.facebook.com; Path=/; Secure", "https://www.facebook.com/");

  assert.equal(first.getCookiesSync("https://www.facebook.com/").find(cookie => cookie.key === "c_user")?.value, "111111");
  assert.equal(second.getCookiesSync("https://www.facebook.com/").some(cookie => cookie.key === "c_user"), false);

  second.setCookieSync("c_user=222222; Domain=.facebook.com; Path=/; Secure", "https://www.facebook.com/");
  assert.equal(first.getCookiesSync("https://www.facebook.com/").find(cookie => cookie.key === "c_user")?.value, "111111");
  assert.equal(second.getCookiesSync("https://www.facebook.com/").find(cookie => cookie.key === "c_user")?.value, "222222");

  console.log("Login CookieJar isolation tests passed.");
}

main().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
