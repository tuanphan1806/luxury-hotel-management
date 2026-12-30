import type { MouseEventHandler } from "react";
import styles from "./ReservationAction.module.css";

const paths = {
  checkIn: "M10 4h10v16H10M3 12h12m-5-5 5 5-5 5",
  checkOut: "M10 4H4v16h6m-1-8h12m-5-5 5 5-5 5",
  history: "M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v5l3 2",
  extend: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0M12 7v5l3 2",
  services: "M4 16a8 8 0 0 1 16 0M2 16h20M3.5 19h17M12 8V5m-1.5 0h3",
  folder: "M3 6a2 2 0 0 1 2-2h5l2 3h7a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2ZM3 10h18",
  receipt: "M5 3l2 1.5L9.5 3 12 4.5 14.5 3 17 4.5 19 3v18l-2-1.5-2.5 1.5-2.5-1.5-2.5 1.5-2.5-1.5L5 21Zm4 6h6m-6 4h6",
  print: "M6 9V3h12v6M6 17H3V9h18v8h-3M6 14h12v7H6ZM17 11.5h1",
  cancel: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0M9 9l6 6m0-6-6 6",
  decline: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0M6 18 18 6",
  confirm: "M4 12l5 5L20 6",
  money: "M2 5h20v14H2zM15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0M5 12h.3m13.4 0h.3",
  room: "M3 18v-6m18 6v-6M3 16h18M3 12h18M5 12V5h14v7M8 12V9h8v3",
  calendar: "M3 5h18v16H3zM7 3v4m10-4v4M3 10h18M7 14h2m3 0h2m-7 3h2",
};

type Icon = keyof typeof paths;

export function ReservationIcon({ name }: { name: Icon }) {
  return (
    <svg aria-hidden="true" className="size-4 shrink-0" viewBox="0 0 24 24" fill="none"
      stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
      <path d={paths[name]} />
    </svg>
  );
}

type Tone = "navy" | "green" | "sky" | "amber" | "rose" | "slate" | "purple" | "mint" | "sand" | "azure";

export type ReservationAction = {
  id: string;
  icon: Icon;
  tone: Tone;
  label: string;
  title?: string;
  wide?: boolean;
  disabled?: boolean;
  onClick: MouseEventHandler<HTMLButtonElement>;
};

// Arrange only the actions already allowed for this booking. DOM and tab order stay in sync.
function arrange(actions: ReservationAction[]) {
  const full: ReservationAction[] = [];
  const pairs: ReservationAction[] = [];
  for (const action of actions) {
    if (action.wide) full.push(action);
    else pairs.push(action);
  }

  // History is always supplied last. Make room for it on the right when the count is odd.
  if (pairs.length % 2 === 1) {
    if (pairs.at(-1)?.id !== "history") {
      const last = pairs.length - 1;
      pairs[last] = { ...pairs[last], wide: true };
    } else if (pairs.length > 1) {
      const promote = pairs.find(item => item.id === "services")
        ?? pairs.find(item => item.id === "cancellation-record") ?? pairs[0];
      full.push({ ...promote, wide: true });
      return [...full, ...pairs.filter(item => item !== promote)];
    }
  }
  return [...full, ...pairs];
}

// Table, booking card and expanded refund queue use the same layout.
export function ReservationActions({ actions, reservationId }: { actions: ReservationAction[]; reservationId?: number }) {
  if (!actions.length) return null;
  return (
    <div data-keep-clear-corner className="@container/actions ml-auto max-w-[600px]">
      <div className="grid grid-cols-1 gap-[12px] @min-[248px]/actions:grid-cols-2">
        {arrange(actions).map(action => (
          <button
            key={action.id}
            type="button"
            data-modal-return-key={reservationId == null ? undefined : `reservation:${reservationId}:${action.id}`}
            title={action.title}
            disabled={action.disabled}
            onClick={action.onClick}
            className={`inline-flex min-h-11 min-w-0 items-center justify-center gap-1.5 rounded-lg border px-1 py-[5px] text-center text-xs font-semibold leading-4 tabular-nums disabled:opacity-[.54] ${styles.action} ${styles[action.tone]} ${action.wide ? "col-span-full" : action.id === "history" ? "@min-[248px]/actions:col-start-2" : ""}`}
          >
            <ReservationIcon name={action.icon} />
            <span className="min-w-0 text-balance [overflow-wrap:anywhere]">{action.label}</span>
          </button>
        ))}
      </div>
    </div>
  );
}
