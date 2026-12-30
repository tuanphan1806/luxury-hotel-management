"use client";

import { useEffect, useState } from "react";
import { cachedGet } from "@/lib/api";

export type DashboardRole = "ADMIN" | "STAFF" | "CUSTOMER" | null;

type DashboardUserProfile = {
  id?: number;
  type?: string;
  role?: string;
};

const normalizeRole = (profile?: DashboardUserProfile): DashboardRole => {
  const value = String(profile?.role || profile?.type || "")
    .replace("ROLE_", "")
    .toUpperCase();
  return value === "ADMIN" || value === "STAFF" || value === "CUSTOMER" ? value : null;
};

export function useDashboardRole() {
  const [profile, setProfile] = useState<DashboardUserProfile>();
  const role = normalizeRole(profile);

  useEffect(() => {
    let active = true;

    const loadRole = async () => {
      try {
        const response = await cachedGet<{ data?: DashboardUserProfile }>("/api/user/me", { ttlMs: 5_000 });
        if (active) setProfile(response.data?.data);
      } catch {
        if (active) setProfile(undefined);
      }
    };

    void loadRole();
    return () => {
      active = false;
    };
  }, []);

  return {
    operatorScope: profile?.id && (role === "ADMIN" || role === "STAFF") ? `${role}:${profile.id}` : null,
    role,
    isAdmin: role === "ADMIN",
    isStaff: role === "STAFF",
  };
}
