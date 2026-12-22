"use strict";
const assert = require("node:assert/strict");
const { fetchFacebookCryptoAuthToken, FACEBOOK_CAT_GRAPHQL_DOC_ID } = require("../dist/index.js");

const graphQL = (token = "cat-fixture-value") => ({
  data: { secure_message_over_wa_cat_query: { encrypted_serialized_cat: token } }
});
const options = (request) => ({
  fbid: "123456789",
  fbDtsg: "dtsg-test",
  cookies: "c_user=123456789; xs=session",
  userAgent: "OmegA-test",
  request
});

(async () => {
  let captured;
  const token = await fetchFacebookCryptoAuthToken(options(async (form) => {
    captured = form;
    return { data: 'for (;;);' + JSON.stringify(graphQL()) };
  }));
  assert.equal(token, "cat-fixture-value");
  assert.equal(captured.doc_id, FACEBOOK_CAT_GRAPHQL_DOC_ID);
  assert.equal(captured.__user, "123456789");
  assert.equal(captured.fb_dtsg, "dtsg-test");

  assert.equal(
    await fetchFacebookCryptoAuthToken(options(async () => graphQL("parsed-cat"))),
    "parsed-cat"
  );
  assert.equal(
    await fetchFacebookCryptoAuthToken(options(async () => ({
      status: 200,
      headers: { "content-type": "application/json; charset=utf-8" },
      data: graphQL("axios-parsed-cat")
    }))),
    "axios-parsed-cat"
  );
  assert.equal(
    await fetchFacebookCryptoAuthToken(options(async () => ({
      status: 200,
      headers: { "content-type": "application/json" },
      data: JSON.stringify(graphQL("axios-string-cat"))
    }))),
    "axios-string-cat"
  );

  await assert.rejects(fetchFacebookCryptoAuthToken(options(async () => ({
    status: 200,
    headers: { "content-type": "application/json" },
    data: { errors: [{ message: "private server detail", extensions: { code: "CAT_UNAVAILABLE" } }] }
  }))), /GraphQL response contained 1 error/);
  await assert.rejects(fetchFacebookCryptoAuthToken(options(async () => ({ data: "{not-json" }))), /not valid JSON/);
  await assert.rejects(fetchFacebookCryptoAuthToken(options(async () => ({ data: "{}" }))), /missing from the GraphQL response/);
  await assert.rejects(fetchFacebookCryptoAuthToken(options(async () => null)), /unsupported response body/);
  await assert.rejects(fetchFacebookCryptoAuthToken({
    ...options(async () => ({})), fbDtsg: ""
  }), /fb_dtsg/);
  console.log("Messenger CAT request/response fixture tests passed");
})().catch((error) => { console.error(error); process.exitCode = 1; });
