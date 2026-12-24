"use strict";
const assert = require("node:assert/strict");
const { formatMessagesGraphQLResponse } = require("../dist/index.js");

const quoted = {
  message_id: "quoted-message-42",
  message: { text: "Original message text" },
  message_sender: { id: "sender-7" }
};
const rawMessage = {
  __typename: "UserMessage",
  message_id: "reply-message-99",
  message_sender: { id: "sender-8" },
  timestamp_precise: "1766500000000",
  message: { text: "This is my reply", ranges: [] },
  blob_attachments: [],
  extensible_attachment: null,
  sticker: null,
  message_reactions: [],
  replied_to_message: quoted,
  message_metadata: {
    reply_context: {
      reply_source_message_id: "quoted-message-42"
    }
  }
};
const response = {
  o0: {
    data: {
      message_thread: {
        thread_key: { thread_fbid: "thread-1" },
        thread_type: "GROUP",
        messages: { nodes: [rawMessage] }
      }
    }
  }
};

const [formatted] = formatMessagesGraphQLResponse(response);
assert.equal(formatted.messageID, "reply-message-99");
assert.equal(formatted.body, "This is my reply");
assert.deepEqual(formatted.replyMetadata.replied_to_message, quoted);
assert.deepEqual(formatted.replyMetadata.message_metadata.reply_context, {
  reply_source_message_id: "quoted-message-42"
});

// Metadata can also be nested inside the GraphQL message body envelope.
const nestedResponse = structuredClone(response);
delete nestedResponse.o0.data.message_thread.messages.nodes[0].replied_to_message;
nestedResponse.o0.data.message_thread.messages.nodes[0].message.reply_to_message = quoted;
const [nestedFormatted] = formatMessagesGraphQLResponse(nestedResponse);
assert.deepEqual(nestedFormatted.replyMetadata.message.reply_to_message, quoted);

// Matrix-style relations keep the exact event ID used to identify the replied-to bubble.
const matrixResponse = structuredClone(response);
const matrixMessage = matrixResponse.o0.data.message_thread.messages.nodes[0];
delete matrixMessage.replied_to_message;
delete matrixMessage.message_metadata;
matrixMessage["m.relates_to"] = {
  "m.in_reply_to": { event_id: "$original-event-123" }
};
const [matrixFormatted] = formatMessagesGraphQLResponse(matrixResponse);
assert.deepEqual(matrixFormatted.replyMetadata["m.relates_to"]["m.in_reply_to"], {
  event_id: "$original-event-123"
});

// A direct Facebook reply-source ID must also survive FCA formatting.
const idOnlyResponse = structuredClone(response);
const idOnlyMessage = idOnlyResponse.o0.data.message_thread.messages.nodes[0];
delete idOnlyMessage.replied_to_message;
delete idOnlyMessage.message_metadata;
idOnlyMessage.reply_source_message_id = "quoted-message-42";
const [idOnlyFormatted] = formatMessagesGraphQLResponse(idOnlyResponse);
assert.equal(idOnlyFormatted.replyMetadata.reply_source_message_id, "quoted-message-42");

// The working FCA Delta formatter uses repliedToMessage and emits messageReply.
const deltaReplyResponse = structuredClone(response);
const deltaReplyMessage = deltaReplyResponse.o0.data.message_thread.messages.nodes[0];
delete deltaReplyMessage.replied_to_message;
delete deltaReplyMessage.message_metadata;
deltaReplyMessage.repliedToMessage = {
  body: "Quoted from Delta",
  messageMetadata: {
    messageId: "quoted-message-42",
    actorFbId: "sender-7"
  }
};
const [deltaReplyFormatted] = formatMessagesGraphQLResponse(deltaReplyResponse);
assert.deepEqual(deltaReplyFormatted.replyMetadata.repliedToMessage, {
  body: "Quoted from Delta",
  messageMetadata: {
    messageId: "quoted-message-42",
    actorFbId: "sender-7"
  }
});

console.log("Reply metadata preservation tests passed");
