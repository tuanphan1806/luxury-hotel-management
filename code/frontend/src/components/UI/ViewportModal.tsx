"use client";

import React, { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";

const FOCUSABLE_SELECTOR = [
  "a[href]",
  "button:not([disabled])",
  "input:not([disabled])",
  "select:not([disabled])",
  "textarea:not([disabled])",
  "[tabindex]:not([tabindex='-1'])",
].join(",");

let activeScrollLocks = 0;
let bodyOverflowBeforeFirstModal = "";

function lockDocumentScroll() {
  if (activeScrollLocks === 0) {
    bodyOverflowBeforeFirstModal = document.body.style.overflow;
  }
  activeScrollLocks += 1;
  document.body.style.overflow = "hidden";
}

function unlockDocumentScroll() {
  activeScrollLocks = Math.max(0, activeScrollLocks - 1);
  if (activeScrollLocks === 0) {
    document.body.style.overflow = bodyOverflowBeforeFirstModal;
  }
}

interface ViewportModalProps {
  open: boolean;
  onClose: () => void;
  onBackdropClose?: () => void;
  labelledBy: string;
  describedBy?: string;
  busy?: boolean;
  children: React.ReactNode;
  panelClassName?: string;
  backdropClassName?: string;
  zIndexClassName?: string;
  ariaModal?: boolean;
  testId?: string;
  variant?: "center" | "drawer";
}

/**
 * Viewport-owned modal shell used by guest and operations forms.
 * It portals outside transformed layouts, traps focus, locks page scroll and
 * keeps long content inside a bounded panel instead of scrolling the backdrop.
 */
export default function ViewportModal({
  open,
  onClose,
  onBackdropClose,
  labelledBy,
  describedBy,
  busy = false,
  children,
  panelClassName = "max-w-xl",
  backdropClassName = "bg-[#091E30]/68",
  zIndexClassName = "z-[80]",
  ariaModal = true,
  testId,
  variant = "center",
}: ViewportModalProps) {
  const [mounted, setMounted] = useState(false);
  const panelRef = useRef<HTMLDivElement>(null);
  const onCloseRef = useRef(onClose);
  const busyRef = useRef(busy);

  useEffect(() => setMounted(true), []);
  useEffect(() => {
    onCloseRef.current = onClose;
    busyRef.current = busy;
  }, [busy, onClose]);

  useEffect(() => {
    if (!open || !mounted) return;

    const previousFocus = document.activeElement instanceof HTMLElement
      ? document.activeElement
      : null;
    lockDocumentScroll();

    const frame = window.requestAnimationFrame(() => {
      const preferred = panelRef.current?.querySelector<HTMLElement>("[data-modal-autofocus]");
      const firstFocusable = panelRef.current?.querySelector<HTMLElement>(FOCUSABLE_SELECTOR);
      (preferred || firstFocusable || panelRef.current)?.focus();
    });

    const handleKeyDown = (event: KeyboardEvent) => {
      const openDialogs = document.querySelectorAll<HTMLElement>("[role='dialog'][aria-modal='true']");
      if (openDialogs[openDialogs.length - 1] !== panelRef.current) return;
      if (event.key === "Escape") {
        if (!busyRef.current) onCloseRef.current();
        return;
      }
      if (event.key !== "Tab" || !panelRef.current) return;

      const focusable = Array.from(
        panelRef.current.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR),
      ).filter((element) => !element.hasAttribute("disabled") && element.offsetParent !== null);
      if (focusable.length === 0) {
        event.preventDefault();
        panelRef.current.focus();
        return;
      }

      const first = focusable[0];
      const last = focusable[focusable.length - 1];
      const active = document.activeElement;
      const onHeading = active instanceof HTMLElement && panelRef.current.contains(active)
        && active.matches("[data-modal-autofocus][tabindex='-1']");
      if (event.shiftKey && (active === first || onHeading)) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && active === last) {
        event.preventDefault();
        first.focus();
      }
    };

    window.addEventListener("keydown", handleKeyDown);
    return () => {
      window.cancelAnimationFrame(frame);
      window.removeEventListener("keydown", handleKeyDown);
      unlockDocumentScroll();
      // Responsive lists can hide the original trigger while the dialog is open.
      // Only opt-in triggers can hand focus to their visible counterpart.
      const returnKey = previousFocus?.dataset.modalReturnKey;
      if (previousFocus && returnKey && !previousFocus.getClientRects().length) {
        const selector = `[data-modal-return-key="${CSS.escape(returnKey)}"]:not(:disabled)`;
        const triggers = document.querySelectorAll<HTMLElement>(selector);
        Array.from(triggers).find(el => el.getClientRects().length > 0)?.focus();
      } else {
        previousFocus?.focus();
      }
    };
  }, [mounted, open]);

  if (!mounted || !open) return null;

  const isDrawer = variant === "drawer";

  return createPortal(
    <div
      className={`ux-modal-backdrop fixed inset-0 overflow-hidden ${
        isDrawer
          ? "flex items-end justify-center p-0 sm:items-stretch sm:justify-end"
          : "grid place-items-center p-2 sm:p-4"
      } ${zIndexClassName} ${backdropClassName}`}
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) event.preventDefault();
      }}
      onClick={(event) => {
        if (event.target !== event.currentTarget || busy) return;
        event.stopPropagation();
        (onBackdropClose || onClose)();
      }}
      data-testid={testId}
    >
      <div
        ref={panelRef}
        role="dialog"
        aria-modal={ariaModal || undefined}
        aria-hidden={ariaModal ? undefined : true}
        aria-labelledby={labelledBy}
        aria-describedby={describedBy}
        aria-busy={busy || undefined}
        tabIndex={-1}
        className={`${isDrawer ? "ux-modal-drawer" : "ux-modal-panel"} flex min-h-0 w-full flex-col overflow-hidden border border-white/20 bg-white shadow-2xl outline-none ${
          isDrawer
            ? "max-h-[88dvh] rounded-t-2xl sm:h-full sm:max-h-none sm:rounded-none sm:rounded-l-2xl"
            : "max-h-[calc(100dvh-1rem)] rounded-xl sm:max-h-[calc(100dvh-2rem)]"
        } ${panelClassName}`}
      >
        {children}
      </div>
    </div>,
    document.body,
  );
}
