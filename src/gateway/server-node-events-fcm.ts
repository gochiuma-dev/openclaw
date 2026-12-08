// fork: registers an Android node's FCM token so nodes.wake can reach it without a live socket.
import { registerFcmRegistration } from "../infra/push-fcm.js";
import type { NodeApnsRegistrationAuthority } from "./server-node-events-apns.js";
import type { NodeEventContext } from "./server-node-events-types.js";
import { formatForLog } from "./ws-log.js";

export async function registerNodeFcmEvent(
  ctx: Pick<NodeEventContext, "logGateway">,
  nodeId: string,
  obj: Record<string, unknown>,
  authority: NodeApnsRegistrationAuthority | undefined,
): Promise<"pairing-changed" | undefined> {
  const token = typeof obj.token === "string" ? obj.token : "";
  const projectId = typeof obj.projectId === "string" ? obj.projectId : "";
  try {
    // The same pairing authority as APNs: only the live connection of the current pairing may
    // bind a push address to this node.
    const pairingGeneration = await authority?.resolveApnsRegistrationGeneration?.();
    if (!pairingGeneration) {
      ctx.logGateway.warn(
        `push fcm register rejected node=${nodeId}: stale or invalidated pairing session`,
      );
      return "pairing-changed";
    }
    authority?.assertApnsRegistrationCurrent?.();
    registerFcmRegistration({ nodeId, token, projectId, pairingGeneration });
    ctx.logGateway.warn(`push fcm registered node=${nodeId} project=${projectId}`);
  } catch (err) {
    ctx.logGateway.warn(`push fcm register failed node=${nodeId}: ${formatForLog(err)}`);
  }
  return undefined;
}
