const assert = require("node:assert/strict");
const { formatMessagesGraphQLResponse, createParseDelta, createGetThreadHistoryQuery } = require("../dist/cjs.cjs");

const message = {
  __typename: "UserMessage",
  message_id: "mid-1",
  message_sender: { id: "12345" },
  timestamp_precise: "1798048000000",
  message: { text: "hello", ranges: [] },
  blob_attachments: [],
  extensible_attachment: null,
  message_reactions: [],
  unread: false,
  snippet: "hello"
};

const thread = messages => ({
  message_thread: {
    thread_key: { other_user_id: "12345" },
    thread_type: "ONE_TO_ONE",
    messages
  }
});

function assertFormatted(response, label) {
  const result = formatMessagesGraphQLResponse(response);
  assert.equal(result.length, 1, label + " should return one message");
  assert.equal(result[0].messageID, "mid-1");
  assert.equal(result[0].threadID, "12345");
  assert.equal(result[0].senderID, "12345");
  assert.equal(result[0].body, "hello");
}

assertFormatted(thread({ nodes: [message] }), "nodes connection");
assertFormatted(
  { o0: { data: "for (;;);" + JSON.stringify(thread({ nodes: [message] })) } },
  "anti-XSSI-prefixed serialized Facebook batch data envelope"
);
const unwrappedMessages = formatMessagesGraphQLResponse(
  { o0: { data: { messages: { nodes: [message] } } } },
  "12345"
);
assert.equal(unwrappedMessages.length, 1, "unwrapped o0 message connection should use the requested thread ID");
assert.equal(unwrappedMessages[0].threadID, "12345");
const { stripThreadListCursorEcho } = require("../dist/cjs.cjs");
const cursor = 1798048000000;
const cursorRow = { updated_time_precise: String(cursor) };
const olderRow = { updated_time_precise: String(cursor - 1000) };
assert.deepEqual(stripThreadListCursorEcho([cursorRow, olderRow], cursor), [olderRow]);
assert.deepEqual(stripThreadListCursorEcho([olderRow], cursor), [olderRow]);
assert.deepEqual(stripThreadListCursorEcho([olderRow], null), [olderRow]);
assertFormatted(thread({ edges: [{ node: message }] }), "edges connection");
assertFormatted(thread([message]), "direct messages array");
assertFormatted(thread({ data: [message] }), "data array");
assertFormatted(thread({ edges: { nodes: [message] } }), "nested edges/nodes");
assertFormatted({ data: { o0: { data: thread({ nodes: [message] }) } } }, "nested batch data envelope");
assertFormatted({ o0: { data: thread({ nodes: [message] }) } }, "Facebook GraphQL batch o0.data.message_thread envelope");
assertFormatted(
  { o0: { data: { conversation: { message_list: { results: [message] } } } } },
  "unknown message_list/results connection in Facebook batch envelope"
);
assertFormatted(
  { o0: { data: { history_page: [message] } } },
  "unlabelled but recognizable message array in Facebook batch envelope"
);
assertFormatted(
  { o0: { data: { messageThread: { messages_page: { items: [message] } } } } },
  "messages_page/items connection without a legacy thread key"
);
assertFormatted({ o0: JSON.stringify({ data: thread({ nodes: [message] }) }) }, "serialized Facebook GraphQL batch o0 envelope");
assertFormatted(
  { data: { o0: { payload: { result: { data: { message_thread: thread({ nodes: [message] }).message_thread } } } } } },
  "deeply nested Facebook response envelope"
);
assertFormatted(
  { message_thread: null, data: { o0: { data: { result: thread({ nodes: [message] }) } } } },
  "null top-level field with nested valid response"
);

let deeplyWrappedResponse = thread({ nodes: [message] });
for (let index = 0; index < 15; index++) {
  deeplyWrappedResponse = { payload: deeplyWrappedResponse };
}
assertFormatted(deeplyWrappedResponse, "response nested beyond the previous traversal depth");

assert.throws(
  () => formatMessagesGraphQLResponse({ message_thread: { thread_key: { other_user_id: "12345" }, messages: { cursor: "x" } } }),
  /messages: cursor/
);
assertFormatted({
  o0: {
    data: {
      messageThread: {
        threadKey: { otherUserId: "12345" },
        messages: { nodes: [message] }
      }
    }
  }
}, "camelCase messageThread response inside Facebook o0 envelope");
const renamedThreadContainer = {
  thread_key: { other_user_id: "12345" },
  thread_type: "ONE_TO_ONE",
  messages: { nodes: [message] }
};
assertFormatted(
  { o0: { data: { conversation: renamedThreadContainer } } },
  "thread-key shape inside a renamed Facebook container"
);
assertFormatted(
  { o0: { data: { message_thread_v2: renamedThreadContainer } } },
  "message_thread_v2 response envelope"
);
assertFormatted(
  { o0: { data: { thread: {
    thread_key: { other_user_id: "12345" },
    messages_connection: { edges: [{ node: message }] }
  } } } },
  "renamed messages connection field"
);

const parseDelta = createParseDelta({
  parseAndCheckLogin: () => (response) => response
});
const parsedEvents = [];
const parserContext = { userID: "1001", globalOptions: { listenEvents: true, selfListen: true } };
const collectEvent = (error, event) => {
  if (!error && event) parsedEvents.push(event);
};
parseDelta({}, {}, parserContext, collectEvent, {
  delta: {
    class: "ReadReceipt",
    threadKey: { threadFbId: "987654321" },
    actorFbId: "2002",
    timestamp: 1798048001000
  }
});
assert.equal(parsedEvents[0]?.type, "read_receipt", "ReadReceipt deltas should reach the Android event bridge");
assert.equal(parsedEvents[0]?.threadID, "987654321");
assert.equal(parsedEvents[0]?.reader, "2002");

const clientPayload = {
  deltas: [{
    deltaMessageReply: {
      message: {
        body: "group reply",
        messageMetadata: { messageId: "mid-group-reply", actorFbId: "2003", timestamp: 1798048002000 }
      },
      threadKey: { threadFbId: "987654321" }
    }
  }]
};
const payloadBytes = Array.from(Buffer.from(JSON.stringify(clientPayload), "utf8"));
parseDelta({}, {}, parserContext, collectEvent, {
  delta: { class: "ClientPayload", payload: payloadBytes }
});
const groupReply = parsedEvents.find((event) => event?.type === "message_reply");
assert.ok(groupReply, "group reply with an outer thread key should be emitted");
assert.equal(groupReply.threadID, "987654321");
assert.equal(groupReply.isGroup, true);

async function assertHistoryGraphQLBatchContract() {
  let capturedForm = null;
  const getThreadHistory = createGetThreadHistoryQuery({
    defaultFuncs: {
      async post(_url, _jar, form) {
        capturedForm = form;
        return {
          status: 200,
          data: [thread({ nodes: [message] }), {
            successful_results: 1,
            error_results: 0,
            failed_results: 0
          }],
          config: { method: "POST", url: "https://www.facebook.com/api/graphqlbatch/" }
        };
      }
    },
    ctx: { jar: {}, userID: "1001" }
  });
  const rows = await getThreadHistory("987654321", 30, null);
  assert.equal(rows.length, 1, "history query should parse the batch message row");
  assert.equal(Object.hasOwn(capturedForm, "method"), false, "history batch must not send unsupported top-level method metadata");
  assert.equal(Object.hasOwn(capturedForm, "response_format"), false, "history batch must not send unsupported response metadata");
  assert.equal(Object.hasOwn(capturedForm, "batch_name"), false, "history batch must not send unsupported batch metadata");
  const query = JSON.parse(capturedForm.queries).o0;
  assert.equal(query.doc_id, "1498317363570230");
  assert.equal(query.query_params.id, "987654321");
  assert.equal(query.query_params.message_limit, 30);
  assert.equal(Object.hasOwn(query.query_params, "before"), true,
    "first page must include the explicit before field used by the working EryXen request contract");
  assert.equal(query.query_params.before, null,
    "first page before cursor must be explicitly null");


}

async function assertRateLimitDoesNotTriggerFallback() {
  let requestCount = 0;
  const getThreadHistory = createGetThreadHistoryQuery({
    defaultFuncs: {
      async post() {
        requestCount++;
        return {
          status: 200,
          data: [{
            o0: { errors: [{ message: "Rate limit exceeded", severity: "CRITICAL", code: 1675004 }] }
          }, {
            successful_results: 0,
            error_results: 1,
            failed_results: 0
          }],
          config: { method: "POST", url: "https://www.facebook.com/api/graphqlbatch/" }
        };
      }
    },
    ctx: { jar: {}, userID: "1001" }
  });
  await assert.rejects(
    getThreadHistory("987654321", 30, null),
    /1675004|Rate limit exceeded/,
    "Facebook account throttles must be surfaced without compatibility retries"
  );
  assert.equal(requestCount, 1,
    "a 1675004 rate limit must not trigger the alternate GraphQL document or Mercury fallback");
}

Promise.all([assertHistoryGraphQLBatchContract(), assertRateLimitDoesNotTriggerFallback()]).then(() => {
  console.log("Thread history, read receipt, and group reply compatibility tests passed");
}).catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
