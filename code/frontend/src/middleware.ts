import { NextRequest, NextResponse } from "next/server";

// The image optimizer is shared across viewers. Receipts use the authenticated
// byte endpoint directly, including when an old public URL is still cached.
export function middleware(request: NextRequest) {
  const source = request.nextUrl.searchParams.get("url");
  if (!source) return NextResponse.next();
  try {
    let path = new URL(source, request.nextUrl.origin).pathname;
    for (let i = 0; i < 3 && path.includes("%"); i++) path = decodeURIComponent(path);
    const parts = path.toLowerCase().split(/[\\/]/);
    if (!path.includes("%") && !parts.some(part =>
      part === "refund_proofs" || part === "refund-proofs" || part === "private-receipt"
    ) && !path.toLowerCase().endsWith("/_next/image")) return NextResponse.next();
  } catch {
    // Let malformed input take the same non-cacheable exit as private media.
  }
  return new NextResponse(null, { status: 404, headers: { "Cache-Control": "private, no-store" } });
}

export const config = { matcher: "/_next/image" };
