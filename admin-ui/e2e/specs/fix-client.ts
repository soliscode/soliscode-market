import { Socket } from 'node:net';

// T-0195: a minimal FIX 4.4 order-entry client, enough to put live order flow into the venue under
// the admin UI's browser tests (book and trade-stats panels): logon, NewOrderSingle, execution
// reports, heartbeats. Not a general FIX engine.

const SOH = '\u0001';

/** One FIX message as tag → value. */
export type FixMessage = Map<string, string>;

function timestamp(): string {
  const d = new Date();
  const pad = (n: number, w = 2) => String(n).padStart(w, '0');
  return `${String(d.getUTCFullYear())}${pad(d.getUTCMonth() + 1)}${pad(d.getUTCDate())}-${pad(d.getUTCHours())}:${pad(
    d.getUTCMinutes(),
  )}:${pad(d.getUTCSeconds())}.${pad(d.getUTCMilliseconds(), 3)}`;
}

export class FixClient {
  private readonly socket = new Socket();
  private seq = 1;
  private buffer = '';
  private readonly received: FixMessage[] = [];
  private readonly waiters: Array<() => void> = [];

  private constructor(
    private readonly sender: string,
    private readonly target: string,
  ) {}

  /** Connects and logs on (ResetSeqNumFlag=Y). */
  static async logon(host: string, port: number, sender: string, target: string): Promise<FixClient> {
    const client = new FixClient(sender, target);
    await new Promise<void>((resolve, reject) => {
      client.socket.once('error', reject);
      client.socket.connect(port, host, () => resolve());
    });
    client.socket.on('data', (chunk) => client.onData(chunk.toString('latin1')));
    client.send('A', [['98', '0'], ['108', '30'], ['141', 'Y']]);
    await client.await((m) => m.get('35') === 'A', 15_000);
    return client;
  }

  /** Sends a limit NewOrderSingle and waits for its first execution report. */
  async limitOrder(clOrdId: string, symbol: string, side: 'BUY' | 'SELL', qty: number, price: number): Promise<FixMessage> {
    this.send('D', [
      ['11', clOrdId],
      ['21', '1'],
      ['55', symbol],
      ['54', side === 'BUY' ? '1' : '2'],
      ['60', timestamp()],
      ['38', String(qty)],
      ['40', '2'],
      ['44', String(price)],
      ['59', '0'],
    ]);
    const report = await this.await((m) => m.get('35') === '8' && m.get('11') === clOrdId, 15_000);
    if (report.get('150') === '8') {
      throw new Error(`order ${clOrdId} rejected: ${report.get('58') ?? '(no text)'}`);
    }
    return report;
  }

  /** Waits for an execution report of `clOrdId` with ExecType (150) `execType`. */
  async execReport(clOrdId: string, execType: string): Promise<FixMessage> {
    return this.await((m) => m.get('35') === '8' && m.get('11') === clOrdId && m.get('150') === execType, 15_000);
  }

  close(): void {
    try {
      this.send('5', []);
    } finally {
      this.socket.destroy();
    }
  }

  private send(msgType: string, fields: Array<[string, string]>): void {
    const header: Array<[string, string]> = [
      ['35', msgType],
      ['49', this.sender],
      ['56', this.target],
      ['34', String(this.seq++)],
      ['52', timestamp()],
    ];
    const body = [...header, ...fields].map(([t, v]) => `${t}=${v}${SOH}`).join('');
    const head = `8=FIX.4.4${SOH}9=${String(Buffer.byteLength(body, 'latin1'))}${SOH}`;
    let sum = 0;
    for (const byte of Buffer.from(head + body, 'latin1')) {
      sum += byte;
    }
    this.socket.write(`${head}${body}10=${String(sum % 256).padStart(3, '0')}${SOH}`, 'latin1');
  }

  private onData(text: string): void {
    this.buffer += text;
    for (;;) {
      const end = this.buffer.search(new RegExp(`${SOH}10=\\d{3}${SOH}`));
      if (end < 0) {
        return;
      }
      const raw = this.buffer.slice(0, end + 8);
      this.buffer = this.buffer.slice(end + 8);
      const message: FixMessage = new Map();
      for (const field of raw.split(SOH)) {
        const eq = field.indexOf('=');
        if (eq > 0) {
          message.set(field.slice(0, eq), field.slice(eq + 1));
        }
      }
      if (message.get('35') === '1') {
        this.send('0', [['112', message.get('112') ?? '']]); // TestRequest → Heartbeat
      }
      this.received.push(message);
      this.waiters.splice(0).forEach((wake) => wake());
    }
  }

  private async await(match: (m: FixMessage) => boolean, timeoutMs: number): Promise<FixMessage> {
    const deadline = Date.now() + timeoutMs;
    for (;;) {
      const found = this.received.find(match);
      if (found) {
        return found;
      }
      const left = deadline - Date.now();
      if (left <= 0) {
        throw new Error(`FIX ${this.sender}: no matching message within ${String(timeoutMs)} ms`);
      }
      await new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, left);
        this.waiters.push(() => {
          clearTimeout(timer);
          resolve();
        });
      });
    }
  }
}
