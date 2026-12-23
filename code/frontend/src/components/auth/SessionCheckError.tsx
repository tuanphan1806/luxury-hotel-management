"use client";

import { useLanguage } from "@/components/i18n/LanguageProvider";

export default function SessionCheckError({ retry }: { retry: () => void }) {
  const { localize } = useLanguage();
  return (
    <div className="max-w-sm space-y-4 text-center text-sm text-[#0F2A43]">
      <p role="alert">{localize(
        "Chưa thể xác minh phiên đăng nhập. Hãy kiểm tra kết nối và thử lại.",
        "We could not verify your session. Check your connection and try again.",
      )}</p>
      <button type="button" className="min-h-11 rounded-lg bg-[#0F2A43] px-5 font-semibold text-white" onClick={retry}>
        {localize("Thử lại", "Try again")}
      </button>
    </div>
  );
}
