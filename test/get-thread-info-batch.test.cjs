"use strict";
const assert = require("node:assert/strict");
const { extractGraphqlBatchEntries } = require("../dist/index.js");

const query0 = { data: { message_thread: { thread_key: { other_user_id: "111" } } } };
const query1 = { data: { message_thread: { thread_key: { thread_fbid: "222" } } } };

assert.deepEqual(extractGraphqlBatchEntries([{ o0: query0 }, { o1: query1 }]), [
  { key: "o0", value: query0 },
  { key: "o1", value: query1 }
]);

assert.deepEqual(extractGraphqlBatchEntries([{ o0: query0 }, { o1: query1 }, { successful_results: 2 }]), [
  { key: "o0", value: query0 },
  { key: "o1", value: query1 }
]);

assert.deepEqual(extractGraphqlBatchEntries([{ o0: query0 }, null, "not-an-entry", { successful_results: 1 }]), [
  { key: "o0", value: query0 }
]);
assert.deepEqual(extractGraphqlBatchEntries({ o0: query0 }), []);
console.log("GraphQL thread batch extraction tests passed");
