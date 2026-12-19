export interface WithdrawalDestination {
  id: string;
  verification: string;
  coolingOffUntil?: string | null;
  oobVerificationStatus?: string | null;
}

export function withdrawalDestinationStatus(d: WithdrawalDestination, now = Date.now()) {
  if (d.verification !== "verified" ||
      (d.oobVerificationStatus != null && d.oobVerificationStatus !== "confirmed")) return "verification required";
  if (d.coolingOffUntil != null) {
    const unlock = Date.parse(d.coolingOffUntil);
    if (!Number.isFinite(unlock)) return "status unavailable";
    if (unlock > now) return "cooling-off active";
  }
  return "verified";
}

/** Availability does not authorize a replacement destination. */
export function selectedWithdrawalDestination<T extends WithdrawalDestination>(
  destinations: readonly T[], selectedId: string, now = Date.now(),
): T | undefined {
  if (!selectedId) return undefined;
  return destinations.find(d => d.id === selectedId && withdrawalDestinationStatus(d, now) === "verified");
}
