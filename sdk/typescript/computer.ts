import { APIError, MobileUse, type ComputerAction, type ComputerFrame, type Result } from './index';

type Observation = NonNullable<Result['observation']>;
type ActionOf<K extends ComputerAction['type']> = Extract<ComputerAction, { type: K }>;

export function computerScreenshot(observation: Observation) {
  const image = observation.image;
  if (!image || (image.mime !== 'image/png' && image.mime !== 'image/jpeg') || !image.data) {
    throw new Error('The operation did not return a screenshot.');
  }
  return { type: 'computer_screenshot', image_url: `data:${image.mime};base64,${image.data}`, detail: 'original' } as const;
}

/** Driver for an already approved mobile-use session. The caller owns its lifetime and approvals. */
export class ComputerDriver {
  #frame?: ComputerFrame;

  constructor(private readonly client: MobileUse, private readonly sessionID: string) {}

  async run(actions: ComputerAction[] = [], options: { tree?: boolean; operationID?: string } = {}) {
    const frame = this.#frame;
    this.#frame = undefined;
    const result = await this.client.computer(this.sessionID, { actions, frame, tree: options.tree }, options.operationID);
    if (result.state !== 'succeeded' || !result.observation?.image) {
      throw new APIError(409, result.error?.code ?? result.state, result.error?.message ?? 'Observe again before sending more input.');
    }
    this.#frame = result.observation;
    return result.observation;
  }

  async screenshot() { return computerScreenshot(await this.run()); }
  async click(action: ActionOf<'click'>) { await this.run([action]); }
  async double_click(action: ActionOf<'double_click'>) { await this.run([action]); }
  async drag(action: ActionOf<'drag'>) { await this.run([action]); }
  async move(action: ActionOf<'move'>) { await this.run([action]); }
  async scroll(action: ActionOf<'scroll'>) { await this.run([action]); }
  async keypress(action: ActionOf<'keypress'>) { await this.run([action]); }
  async type(action: ActionOf<'type'>) { await this.run([action]); }
  async wait(_action?: { type: 'wait' }) { await this.run([{ type: 'wait' }]); }
}
