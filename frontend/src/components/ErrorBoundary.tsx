import { Component, type ReactNode } from 'react'

/** Keeps a rendering bug in one page from blanking the whole console. */
export class ErrorBoundary extends Component<{ children: ReactNode; resetKey?: string }, { error: Error | null }> {
  state = { error: null as Error | null }
  static getDerivedStateFromError(error: Error) { return { error } }
  componentDidUpdate(prev: { resetKey?: string }) {
    if (prev.resetKey !== this.props.resetKey && this.state.error) this.setState({ error: null })
  }
  render() {
    if (!this.state.error) return this.props.children
    return (
      <div role="alert" className="rounded-[var(--radius-panel)] border border-bad/30 bg-bad/8 p-5 text-[14px]">
        <p className="font-medium text-ink">This page hit a display error.</p>
        <p className="mt-1 text-muted">Your data is unaffected. Reload the page, or open another section from the menu.</p>
        <button className="mt-3 text-signal hover:underline" onClick={() => this.setState({ error: null })}>Try again</button>
      </div>
    )
  }
}
