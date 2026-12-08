export function Logo({ compact }: { compact?: boolean }) {
  return (
    <div className="flex items-center gap-2.5">
      <svg viewBox="0 0 32 32" className="h-7 w-7" aria-hidden>
        <rect width="32" height="32" rx="9" fill="#111A2E" stroke="#22304D" />
        <path d="M5 17h5.5l3-7 5 13 3-6H27" fill="none" stroke="#3FD8E0" strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round" />
      </svg>
      {!compact && <span className="text-[17px] font-semibold tracking-[-0.01em]">PulsePipe</span>}
    </div>
  )
}
