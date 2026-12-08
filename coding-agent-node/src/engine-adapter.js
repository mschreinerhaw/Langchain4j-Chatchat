import { createCodingRun } from './runner.js';
import { createRuntimeModel } from './runtime-model.js';
import { CLINE_VERSION } from './sdk-packages.js';

export class ClineEngine {
  type = 'CLINE';
  version = CLINE_VERSION;

  constructor(modelFactory) {
    this.modelFactory = modelFactory;
  }

  createRun(contract, gateway, options) {
    if (options.checkpoint?.engineType && options.checkpoint.engineType !== this.type)
      throw Object.assign(new Error('Native Session checkpoint belongs to a different engine'), { status: 409 });
    const nativeSdk = options.checkpoint?.nativeSdk ?? process.env.CLINE_NATIVE_SDK_ENABLED !== 'false';
    return createCodingRun(contract, gateway, {
      ...options,
      nativeSdk,
      model: this.modelFactory ? this.modelFactory(contract)
        : createRuntimeModel(gateway, contract, options.checkpoint?.modelOrdinal ?? 0, { nativeSdk }),
    });
  }

  recoveryMode(checkpoint) {
    return checkpoint ? 'CHECKPOINT_RESTORED_NEW_SDK' : 'NEW_SDK';
  }
}

export class CodingEngineRegistry {
  #engines;

  constructor(engines) {
    this.#engines = new Map(engines.map(engine => [engine.type, engine]));
    if (this.#engines.size !== engines.length) throw new TypeError('Duplicate Coding Agent engine');
  }

  resolve(contract) {
    const type = contract.runtimeContext?.model?.codingEngine ?? 'CLINE';
    if (type !== 'CLINE' && type !== 'OPENCODE')
      throw Object.assign(new Error('Unsupported Coding Agent engine'), { status: 422, code: 'ENGINE_UNSUPPORTED' });
    const engine = this.#engines.get(type);
    if (!engine)
      throw Object.assign(new Error('Requested Coding Agent engine is unavailable on this Worker'),
        { status: 503, code: 'ENGINE_UNAVAILABLE' });
    return engine;
  }

  list() {
    return [...this.#engines.values()].map(({ type, version }) => ({ type, version }));
  }
}
