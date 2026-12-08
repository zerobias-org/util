import { LoggerEngine } from '@zerobias-org/logger';

export const logger: LoggerEngine = LoggerEngine.root().get('SecretsManager');

/**
 * A secret value as a log line may show it: its keys, nested, and the type of each leaf, never the
 * contents. Debug logging printed whole secrets (an API token at `set_secret`), and a log file is
 * read, copied and attached to tickets far more freely than the secret store it came from.
 */
export function describeSecret(value: unknown): string {
  if (value === null || value === undefined) return String(value);
  if (Array.isArray(value)) return `[${value.length} item(s)]`;
  if (typeof value === 'object') {
    const entries = Object.entries(value as Record<string, unknown>).map(([key, child]) => (
      child !== null && typeof child === 'object' && !Array.isArray(child) ? `${key}:${describeSecret(child)}` : key
    ));
    return `{${entries.join(',')}}`;
  }
  return `<${typeof value}>`;
}

/** Coerce an unknown thrown value to a printable string. */
export function errorMessage(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

export const sleep = async function (min: number, max: number) {
  const minCalc = Math.ceil(min);
  const maxCalc = Math.floor(max);
  const sleepTime = Math.floor(Math.random() * (maxCalc - minCalc + 1)) + minCalc;
   
  return new Promise((resolve) => setTimeout(resolve, sleepTime));
};

export class Semaphore {
  private permits: number;

  private waitQueue: Array<() => void> = [];

  constructor(permits: number) {
    this.permits = permits;
  }

  async acquire(): Promise<void> {
    if (this.permits > 0) {
      this.permits -= 1;
      return;
    }

    return new Promise((resolve) => {
      this.waitQueue.push(resolve);
    });
  }

  release(): void {
    this.permits += 1;
    if (this.waitQueue.length > 0) {
      const resolve = this.waitQueue.shift()!;
      this.permits -= 1;
      resolve();
    }
  }
}
