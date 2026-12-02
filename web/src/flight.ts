/**
 * One request at a time: [run] starts [fn] only when no earlier run is still on its way, so a
 * second click (or a click on another button for the same thing) sends nothing. A page keeps one
 * for as long as it lives; it also tells React state through [onBusy], to disable its buttons.
 */
export class Flight {
  private running = false
  private readonly onBusy: (busy: boolean) => void

  constructor(onBusy: (busy: boolean) => void = () => {}) {
    this.onBusy = onBusy
  }

  get busy(): boolean {
    return this.running
  }

  /** Runs [fn]; true when it ran, false when another run was on its way and this one was dropped. */
  async run(fn: () => Promise<void>): Promise<boolean> {
    if (this.running) return false
    this.running = true
    this.onBusy(true)
    try {
      await fn()
      return true
    } finally {
      this.running = false
      this.onBusy(false)
    }
  }
}
