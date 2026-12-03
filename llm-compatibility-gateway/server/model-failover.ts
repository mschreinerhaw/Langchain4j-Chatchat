import { GatewayError, type Model, type Service } from './config.js';
import { classifyModelFailure } from './upstream-error-log.js';
import { translate } from './proxy.js';

type Route = { model: Model; service: Service };
type Circuit = { reason: NonNullable<GatewayError['failure']>; until: number };

/** Only configured, already authorized mappings can receive the original request. */
export function modelRoutes(primary: Route, visible: Model[], services: Service[]): Route[] {
  const routes = [primary];
  for (const alias of primary.model.fallbackAliases ?? []) {
    const model = visible.find(candidate => candidate.alias === alias && candidate.enabled);
    const service = services.find(candidate => candidate.id === model?.service && candidate.enabled);
    if (!model || !service || routes.some(route => route.service.id === service.id)) continue;
    if (Object.entries(primary.model.capabilities).some(([key, capability]) =>
      (capability === 'supported' || capability === 'configured') &&
      !['supported', 'configured'].includes(model.capabilities[key as keyof Model['capabilities']] ?? ''))) continue;
    if ((primary.model.contextWindow ?? 0) > (model.contextWindow ?? 0) ||
        (primary.model.maxOutput ?? 0) > (model.maxOutput ?? 0)) continue;
    routes.push({model, service});
  }
  return routes;
}

export class ModelFailover {
  private revision = -1;
  private readonly circuits = new Map<string, Circuit>();

  async run<T>(revision: number, routes: Route[], signal: AbortSignal, started: () => boolean,
    invoke: (route: Route) => Promise<T>): Promise<T> {
    if (revision > this.revision) { this.revision = revision; this.circuits.clear(); }
    let last: unknown;
    for (const route of routes) {
      signal.throwIfAborted();
      const id = route.service.id;
      const circuit = this.revision === revision ? this.circuits.get(id) : undefined;
      if (circuit && circuit.until > Date.now()) {
        const reason = circuit.reason;
        last = new GatewayError(reason.category === 'account_unavailable' ? 402 :
          reason.category === 'credential_or_permission' ? 401 : 503,
          'model_route_circuit_open', 'Configured model route is temporarily unavailable', reason);
        continue;
      }
      try { return await invoke(route); }
      catch (error) {
        const failure = translate(error);
        const reason = failure.failure ?? classifyModelFailure(failure.status, undefined, failure.code);
        if (signal.aborted || started() || !['account_unavailable','credential_or_permission','rate_limited',
          'timeout','connection','upstream_unavailable'].includes(reason.category)) throw error;
        const delay = reason.category === 'credential_or_permission' ? Infinity : reason.category === 'account_unavailable'
          ? 300_000 : Math.max(1000, Math.min(60_000, reason.retryAfterMs ?? 5000));
        if (this.revision === revision) this.circuits.set(id, {reason, until: Date.now() + delay});
        last = error;
      }
    }
    throw last ?? new GatewayError(503, 'model_routes_unavailable', 'No authorized model route is available');
  }
}
