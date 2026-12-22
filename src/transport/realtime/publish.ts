import type { MqttPublishClient } from "../contracts/request";

export async function publishRealtimeMessage(params: {
  client: MqttPublishClient | null | undefined;
  topic: string;
  payload: Loose;
  qos?: number;
  retain?: boolean;
  /** Reject instead of queueing an action on an MQTT client that is offline. */
  requireConnected?: boolean;
}): Promise<void> {
  const { client, topic, payload, qos = 1, retain = false, requireConnected = false } = params;

  if (!client || typeof client.publish !== "function") {
    throw new Error("MQTT client is not initialized");
  }

  if (requireConnected && (client as MqttPublishClient & { connected?: boolean }).connected === false) {
    throw new Error("MQTT client is not connected");
  }

  await new Promise<void>((resolve, reject) => {
    const body = typeof payload === "string" ? payload : JSON.stringify(payload);
    client.publish(topic, body, { qos, retain }, (err?: Loose) => {
      if (err) {
        reject(err);
        return;
      }
      resolve();
    });
  });
}
