// fork: per-agent image/PDF understanding models.
//
// Upstream only reads `agents.defaults.imageModel` / `agents.defaults.pdfModel`.
// This projects an agent's own `agents.entries.<id>.imageModel` / `pdfModel`
// onto those defaults so every downstream reader (image tool, PDF tool, media
// understanding, fallback candidates) honors the agent's choice without each
// reader learning about agent entries. Order stays upstream's: an active reply
// model that reads images is still used natively first; these settings apply
// only when it cannot.
import type { OpenClawConfig } from "../../config/types.openclaw.js";
import { resolveAgentEntry } from "../agent-scope-config.js";

function hasModelValue(value: unknown): boolean {
  if (typeof value === "string") {
    return value.trim().length > 0;
  }
  if (!value || typeof value !== "object") {
    return false;
  }
  const record = value as { primary?: unknown; fallbacks?: unknown };
  return (
    (typeof record.primary === "string" && record.primary.trim().length > 0) ||
    (Array.isArray(record.fallbacks) &&
      record.fallbacks.some((entry) => typeof entry === "string" && entry.trim().length > 0))
  );
}

export function scopeAgentMediaModelConfig<T extends OpenClawConfig | undefined>(
  cfg: T,
  agentId: string | undefined,
): T {
  const id = agentId?.trim();
  if (!cfg || !id) {
    return cfg;
  }
  const entry = resolveAgentEntry(cfg, id) as
    | { imageModel?: unknown; pdfModel?: unknown }
    | undefined;
  const imageModel = hasModelValue(entry?.imageModel) ? entry?.imageModel : undefined;
  const pdfModel = hasModelValue(entry?.pdfModel) ? entry?.pdfModel : undefined;
  if (imageModel === undefined && pdfModel === undefined) {
    return cfg;
  }
  const defaults = cfg.agents?.defaults;
  return {
    ...cfg,
    agents: {
      ...cfg.agents,
      defaults: {
        ...defaults,
        ...(imageModel !== undefined ? { imageModel } : {}),
        ...(pdfModel !== undefined ? { pdfModel } : {}),
      },
    },
  } as T;
}
