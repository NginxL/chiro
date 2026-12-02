import { ICONS, type IconName } from './icon-shapes.ts'

export type { IconName }

/**
 * One of chiro's icons (icon-shapes.ts) as inline SVG, in the text's colour. Decorative unless it
 * has a [label]: then screen readers read the label instead.
 */
export function Icon({ name, size = 18, label, className }: { name: IconName; size?: number; label?: string; className?: string }) {
  return (
    <svg
      className={className ? `icon ${className}` : 'icon'}
      viewBox="0 0 24 24"
      width={size}
      height={size}
      fill="none"
      stroke="currentColor"
      strokeWidth={1.75}
      strokeLinecap="round"
      strokeLinejoin="round"
      focusable="false"
      aria-hidden={label ? undefined : true}
      role={label ? 'img' : undefined}
      aria-label={label}
    >
      {ICONS[name].map((s, i) => {
        switch (s[0]) {
          case 'p':
            return <path key={i} d={s[1]} />
          case 'c':
            return <circle key={i} cx={s[1]} cy={s[2]} r={s[3]} />
          case 'r':
            return <rect key={i} x={s[1]} y={s[2]} width={s[3]} height={s[4]} rx={s[5]} />
        }
      })}
    </svg>
  )
}

/** chiro's name: the "i" is the keyhole of the app's icon. */
export function Wordmark({ className }: { className?: string }) {
  return (
    <span className={className ? `wordmark ${className}` : 'wordmark'} aria-label="chiro" role="img">
      <span aria-hidden="true">ch</span>
      <svg className="keyhole" viewBox="0 0 10 24" aria-hidden="true" focusable="false">
        <circle cx="5" cy="5" r="4.3" />
        <path d="M3.2 8.6h3.6L8.4 24H1.6z" />
      </svg>
      <span aria-hidden="true">ro</span>
    </span>
  )
}
