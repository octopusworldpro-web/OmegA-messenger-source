"use strict";
const assert = require("node:assert/strict");
const { createGetThreadInfoQuery } = require("../dist/index.js");

(async () => {
  let graphCalls = 0;
  const persisted = [];
  const cachedRecord = {
    updatedAt: new Date().toISOString(),
    data: { threadID: "123456789", muteUntil: 4102444800 }
  };
  const query = createGetThreadInfoQuery({
    api: {},
    ctx: { jar: { setCookie: async () => undefined } },
    threadData: {
      get: async () => cachedRecord,
      update: async (id, payload) => { persisted.push({ id, payload }); }
    },
    defaultFuncs: {
      post: async () => {
        graphCalls += 1;
        return {
          status: 200,
          data: [{
            o0: {
              data: {
                message_thread: {
                  thread_key: { thread_fbid: "123456789" },
                  mute_until: null,
                  thread_type: "ONE_TO_ONE"
                }
              }
            }
          }]
        };
      }
    }
  });

  const cached = await query("123456789");
  assert.equal(cached.muteUntil, 4102444800, "normal lookup should preserve the fresh DB-cache path");
  assert.equal(graphCalls, 0, "normal lookup should not fetch GraphQL when DB data is fresh");

  const live = await query(["123456789"], { forceRefresh: true });
  assert.equal(graphCalls, 1, "forceRefresh must bypass the fresh DB cache");
  assert.equal(live["123456789"].muteUntil, null, "forced lookup must return Facebook's live unmuted state");
  assert.equal(persisted.length, 1, "forced live data should refresh the database cache");
  assert.equal(persisted[0].id, "123456789");

  console.log("Forced live thread-info refresh tests passed");
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
