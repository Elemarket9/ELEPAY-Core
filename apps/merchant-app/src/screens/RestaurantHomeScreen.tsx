import React, { useCallback, useEffect, useState } from "react";
import { Pressable, RefreshControl, ScrollView, StyleSheet, Text, View } from "react-native";
import {
  accraDaysAgo,
  accraToday,
  colors,
  DailyReportSummary,
  ElepayClient,
  formatMoney,
  MerchantView,
  radius,
  spacing,
  tenderLabel,
  TractionSummary,
} from "@elepay/mobile-core";

interface Props {
  client: ElepayClient;
  merchant: MerchantView;
  onOpenTakings: () => void;
}

/**
 * Home for a non-custodial restaurant: payments go straight to the business, so instead of an ELEPAY
 * balance it shows today's recorded sales and the last 30 days recorded through ELEPAY.
 */
export function RestaurantHomeScreen({ client, merchant, onOpenTakings }: Props) {
  const [today, setToday] = useState<DailyReportSummary | null>(null);
  const [month, setMonth] = useState<TractionSummary | null>(null);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    setRefreshing(true);
    const id = encodeURIComponent(merchant.id);
    const [d, t] = await Promise.allSettled([
      client.call<DailyReportSummary>(`/v1/pos/reports/daily?merchantId=${id}&date=${accraToday()}`),
      client.call<TractionSummary>(`/v1/pos/reports/traction?merchantId=${id}&from=${accraDaysAgo(29)}&to=${accraToday()}`),
    ]);
    setToday(d.status === "fulfilled" ? d.value : null);
    setMonth(t.status === "fulfilled" ? t.value : null);
    const failed = [d, t].find((r) => r.status === "rejected") as PromiseRejectedResult | undefined;
    setError(failed ? (failed.reason instanceof Error ? failed.reason.message : String(failed.reason)) : null);
    setRefreshing(false);
  }, [client, merchant.id]);

  useEffect(() => {
    void load();
  }, [load]);

  return (
    <ScrollView
      style={styles.root}
      contentContainerStyle={styles.content}
      refreshControl={<RefreshControl refreshing={refreshing} onRefresh={() => void load()} tintColor={colors.green} />}
    >
      {error && (
        <View style={styles.errorBox}>
          <Text style={styles.errorText}>{error}</Text>
        </View>
      )}

      <View style={styles.heroCard}>
        <View style={styles.heroTopRow}>
          <Text style={styles.heroLabel}>TODAY&apos;S SALES</Text>
          <View style={styles.codeBadge}>
            <Text style={styles.codeBadgeText}>CODE {merchant.merchantCode}</Text>
          </View>
        </View>
        <Text style={styles.heroValue}>{today ? formatMoney(today.sales.totalCollectedPesewas) : "—"}</Text>
        <Text style={styles.heroSub}>
          {today ? `${today.sales.paidOrderCount} paid · ${today.sales.openOrderCount} open` : "Pull down to refresh"} · paid straight to you
        </Text>
        <Pressable style={styles.heroPrimaryBtn} onPress={onOpenTakings}>
          <Text style={styles.heroPrimaryBtnText}>Check Today&apos;s Takings</Text>
        </Pressable>
      </View>

      <Text style={styles.sectionTitle}>Today by payment</Text>
      <View style={styles.listCard}>
        {!today || today.tenderMix.length === 0 ? (
          <Text style={styles.emptyText}>No payments recorded today.</Text>
        ) : (
          today.tenderMix.map((t, i) => (
            <View key={t.tenderType} style={[styles.row, i > 0 && styles.divider]}>
              <Text style={styles.rowTitle}>{tenderLabel(t.tenderType)} <Text style={styles.rowMeta}>({t.count})</Text></Text>
              <Text style={styles.rowAmount}>{formatMoney(t.amountPesewas)}</Text>
            </View>
          ))
        )}
      </View>

      <Text style={styles.sectionTitle}>Last 30 days</Text>
      <View style={styles.kpiRow}>
        <View style={styles.kpiCard}>
          <Text style={styles.kpiLabel}>RECORDED SALES</Text>
          <Text style={styles.kpiValue}>{month ? formatMoney(month.summary.recordedGmvPesewas) : "—"}</Text>
          <Text style={styles.kpiMeta}>{month ? `${month.summary.paidOrderCount} orders` : ""}</Text>
        </View>
        <View style={styles.kpiCard}>
          <Text style={styles.kpiLabel}>AVERAGE ORDER</Text>
          <Text style={styles.kpiValue}>{month ? formatMoney(month.summary.averageOrderValuePesewas) : "—"}</Text>
          <Text style={styles.kpiMeta}>{month ? `${month.reconciliation.matchedDays} days checked` : ""}</Text>
        </View>
      </View>
      {month && <Text style={styles.disclosure}>{month.disclosure}</Text>}
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: colors.bg },
  content: { padding: spacing.md, paddingBottom: 32 },
  errorBox: {
    padding: 10, borderRadius: radius.sm, backgroundColor: colors.dangerBg,
    borderWidth: 1, borderColor: colors.dangerBorder, marginBottom: spacing.md,
  },
  errorText: { color: colors.danger, fontSize: 13, fontWeight: "600" },
  heroCard: { backgroundColor: colors.greenDeep, borderRadius: radius.lg, padding: spacing.lg, marginBottom: spacing.md },
  heroTopRow: { flexDirection: "row", justifyContent: "space-between", alignItems: "center" },
  heroLabel: { color: "rgba(255,255,255,0.75)", fontSize: 11, fontWeight: "700", letterSpacing: 0.8 },
  codeBadge: { backgroundColor: "rgba(245,197,66,0.18)", paddingHorizontal: 8, paddingVertical: 3, borderRadius: radius.pill },
  codeBadgeText: { color: colors.gold, fontSize: 11, fontWeight: "700" },
  heroValue: { color: "#fff", fontSize: 32, fontWeight: "800", marginTop: 8, letterSpacing: -0.5 },
  heroSub: { color: "rgba(255,255,255,0.75)", fontSize: 12, marginTop: 4 },
  heroPrimaryBtn: { backgroundColor: colors.gold, paddingVertical: 12, borderRadius: radius.sm, alignItems: "center", marginTop: spacing.lg },
  heroPrimaryBtnText: { color: colors.ink, fontSize: 14, fontWeight: "800" },
  sectionTitle: { fontSize: 15, fontWeight: "800", color: colors.ink, marginTop: spacing.sm, marginBottom: spacing.sm },
  listCard: {
    backgroundColor: colors.surface, borderRadius: radius.md, borderWidth: 1, borderColor: colors.line,
    paddingHorizontal: spacing.md, marginBottom: spacing.md,
  },
  emptyText: { color: colors.muted, fontSize: 13, paddingVertical: spacing.md },
  row: { flexDirection: "row", justifyContent: "space-between", alignItems: "center", paddingVertical: 12 },
  divider: { borderTopWidth: 1, borderTopColor: colors.line },
  rowTitle: { fontSize: 14, fontWeight: "700", color: colors.ink },
  rowMeta: { fontSize: 12, fontWeight: "500", color: colors.muted },
  rowAmount: { fontSize: 14, fontWeight: "800", color: colors.ink },
  kpiRow: { flexDirection: "row", gap: 10, marginBottom: spacing.md },
  kpiCard: { flex: 1, backgroundColor: colors.surface, borderRadius: radius.md, borderWidth: 1, borderColor: colors.line, padding: spacing.md },
  kpiLabel: { fontSize: 10, fontWeight: "700", color: colors.muted, letterSpacing: 0.6 },
  kpiValue: { fontSize: 18, fontWeight: "800", color: colors.ink, marginTop: 6 },
  kpiMeta: { fontSize: 11, color: colors.muted, marginTop: 2 },
  disclosure: { fontSize: 11, color: colors.muted, lineHeight: 16 },
});
