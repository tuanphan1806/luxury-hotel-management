import type { ReactNode } from "react";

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

const tones = {
  normal: "border-[#0F2A43]/20 bg-white text-[#0F2A43] hover:bg-[#E5E9ED] [.hotel-dark-mode_&]:border-[#7396AD] [.hotel-dark-mode_&]:hover:border-sky-200",
  primary: "border-transparent bg-[#0F2A43] text-white hover:bg-[#091E30] @min-[580px]/actions:min-w-[156px] [.hotel-dark-mode_&]:border-[#82C5EF] [.hotel-dark-mode_&]:bg-[#26769F] [.hotel-dark-mode_&]:hover:bg-[#216791]",
  approve: "border-transparent bg-emerald-700 text-white hover:bg-emerald-800 @min-[580px]/actions:min-w-[156px] [.hotel-dark-mode_&]:border-emerald-300",
  danger: "border-rose-200 bg-white text-rose-700 hover:bg-rose-50 [.hotel-dark-mode_&]:border-rose-300/75 [.hotel-dark-mode_&]:text-rose-200",
  history: "border-[#B8944F]/30 bg-[#FBFAF6] text-[#0F2A43] hover:bg-[#F1F0EA] ml-auto [.hotel-dark-mode_&]:border-[#C5A56B] [.hotel-dark-mode_&]:hover:border-amber-200",
  warning: "border-amber-300 bg-amber-50 text-amber-900 hover:bg-amber-100",
};

type Props = {
  icon: Icon;
  returnKey?: string;
  tone?: keyof typeof tones;
  wide?: boolean;
  disabled?: boolean;
  onClick: () => void;
  children: ReactNode;
};

export function ReservationAction({ icon, returnKey, tone = "normal", wide, children, disabled, onClick }: Props) {
  // Pair short actions in a narrow cell. Let an unpaired action fill the row, except history.
  const compact = wide ? "basis-full" : "basis-full @min-[248px]/actions:basis-[calc(50%-0.25rem)]";
  const grow = tone === "history" ? "" : "grow @min-[580px]/actions:grow-0";
  return (
    <button type="button" data-modal-return-key={returnKey} disabled={disabled} onClick={onClick}
      className={`inline-flex min-h-11 min-w-0 max-w-full items-center justify-center gap-1.5 rounded-lg border px-1 py-1 text-center text-xs font-semibold leading-4 disabled:opacity-50 @min-[580px]/actions:basis-auto @min-[580px]/actions:gap-2 @min-[580px]/actions:px-4 @min-[580px]/actions:text-[13px] ${tones[tone]} ${compact} ${grow}`}>
      <ReservationIcon name={icon} />
      <span className="min-w-0 text-balance [overflow-wrap:anywhere]">{children}</span>
    </button>
  );
}

// The same actions can appear in a table cell, a booking card, or the refund queue.
export function ReservationActions({ children, trailing }: { children: ReactNode; trailing: ReactNode }) {
  return (
    <div data-keep-clear-corner className="@container/actions not-has-[button]:hidden">
      <div className="flex flex-wrap gap-2">
        <div className="contents flex-wrap gap-2 empty:hidden @min-[580px]/actions:flex">{children}</div>
        <div className="ml-auto contents flex-wrap justify-end gap-2 empty:hidden @min-[580px]/actions:flex">{trailing}</div>
      </div>
    </div>
  );
}
