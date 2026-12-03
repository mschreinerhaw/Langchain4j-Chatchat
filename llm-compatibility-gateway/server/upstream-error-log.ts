import { appendFile, rename, stat } from 'node:fs/promises';
import { isObject, type JsonObject } from '../protocol/rules.js';

export function classifyModelFailure(
  status: number, upstreamCode: unknown, gatewayCode: string, retryAfter?: unknown,
) {
  const code = String(upstreamCode ?? '').toLowerCase();
  let category = 'request_rejected';
  if (['insufficient_quota', 'insufficient_user_quota', 'arrearage', 'account_arrearage', 'account_deactivated',
    'billing_hard_limit_reached', 'balance_insufficient'].includes(code) || status === 402) category = 'account_unavailable';
  else if (['content_filter', 'content_policy_violation', 'safety_refusal'].includes(code)) category = 'content_refusal';
  else if ([401, 403].includes(status)) category = 'credential_or_permission';
  else if (status === 404 || code === 'model_not_found') category = 'model_not_found';
  else if (status === 413 || code === 'context_length_exceeded' || code === 'max_tokens_exceeded') category = 'request_size_or_context';
  else if (status === 429) category = 'rate_limited';
  else if (['unsupported_parameter', 'unsupported_value', 'invalid_parameter'].includes(code)) category = 'parameter_incompatible';
  else if (status === 499 || gatewayCode === 'runtime_deadline_exceeded') category = 'execution_stopped';
  else if (gatewayCode === 'upstream_protocol_error') category = 'response_format';
  else if (status === 504) category = 'timeout';
  else if (['gateway_transport_failed', 'upstream_unavailable'].includes(gatewayCode)) category = 'connection';
  else if ([500, 502, 503].includes(status)) category = 'upstream_unavailable';

  const retryable = ['rate_limited', 'timeout', 'connection', 'upstream_unavailable'].includes(category);
  const retryAfterText = typeof retryAfter === 'string' && retryAfter.length <= 64 ? retryAfter : undefined;
  const retryAfterMs = retryAfterText && (/^\d{1,9}$/.test(retryAfterText)
    ? Number(retryAfterText) * 1000
    : /^\w{3}, [0-9]{2} \w{3} [0-9]{4} [0-9:]{8} GMT$/.test(retryAfterText)
      ? Math.max(0, Date.parse(retryAfterText) - Date.now())
      : undefined);
  return {
    category, retryable,
    recovery: retryable ? 'bounded_retry' : category === 'request_size_or_context' ? 'reduce_request' : 'none',
    ...(retryable && typeof retryAfterMs === 'number' && Number.isFinite(retryAfterMs) ? { retryAfterMs } : {}),
  };
}

export function modelErrorFields(value: unknown): JsonObject {
  if (!isObject(value)) return {};
  const error = isObject(value.error) ? value.error : value;
  const fields: JsonObject = {};
  for (const key of ['code', 'type', 'param', 'message']) {
    const v = error[key] ?? (key === 'message' && typeof value.error === 'string' ? value.error : undefined);
    if (typeof v === 'number' && Number.isSafeInteger(v) && key === 'code') fields[key] = v;
    if (typeof v !== 'string') continue;
    if (key !== 'message') {
      if (/^[A-Za-z0-9_.:/\[\]-]{1,128}$/.test(v)) fields[key] = v;
      continue;
    }
    fields.message = v
      .replace(/\b(?:authorization|api[-_ ]?key|access[-_ ]?token|password|secret|cookie)\b["']?\s*[:=][^\r\n]*/gi, '[REDACTED]')
      .replace(/\bbearer\s+\S+|\bsk-[A-Za-z0-9_-]{8,}/gi, '[REDACTED]')
      .replace(/https?:\/\/[^\s"'<>]+/g, '[URL]')
      .split(/\r?\n/, 1)[0].slice(0, 300);
  }
  return fields;
}

export class UpstreamErrorLog {
  private tail: Promise<void> = Promise.resolve();
  private pending = 0;

  constructor(private readonly file: string, private readonly maxBytes = 8 * 1024 * 1024) {}

  write(record: JsonObject): Promise<void> {
    if (this.pending >= 256) return Promise.resolve();
    this.pending++;
    const line = JSON.stringify({ time: new Date().toISOString(), ...record }) + '\n';
    this.tail = this.tail.then(async () => {
      const size = await stat(this.file).then(info => info.size).catch((error: NodeJS.ErrnoException) => {
        if (error.code === 'ENOENT') return 0;
        throw error;
      });
      if (size && size + Buffer.byteLength(line) > this.maxBytes) await rename(this.file, this.file + '.1');
      await appendFile(this.file, line, { mode: 0o600 });
    }).catch(() => {
      process.stderr.write('Gateway could not write model error log\n');
    }).finally(() => { this.pending--; });
    return this.tail;
  }
}
