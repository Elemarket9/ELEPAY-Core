import React, { useCallback, useEffect, useState } from "react";
import { ActivityIndicator, Pressable, RefreshControl, ScrollView, StyleSheet, Text, TextInput, View } from "react-native";
import {
  accraToday,
  colors,
  DailyReportSummary,
  DECLARABLE_TENDERS,
  DeclarableTender,
  ElepayClient,
  formatMoney,
  getMobileConfig,
  MerchantView,
  parseMoney,
  radius,
  Reconciliation,
  spacing,
  tenderLabel,
} from "@elepay/mobile-core";

interface Props {
  client: ElepayClient;
  merchant: MerchantView;
}

const HINTS: Record<DeclarableTender, string> = {
  CASH: "Counted cash in the drawer",
  EXTERNAL_MOMO: "From your mobile money merchant statement",
  EXTERNAL_CARD: "From the card machine batch report",
  EXTERNAL_POS: "From the other terminal's report",
  BANK_TRANSFER: "From your bank statement",
};

function signed(v: number): string {
  if (v === 0) return formatMoney(0);
  return (v > 0 ? "+" : "−") + formatMoney(Math.abs(v));
}

/** End-of-day check: the owner enters what they actually hold and ELEPAY shows any difference. */
export function TakingsScreen({ client, merchant }: Props) {
  const today = accraToday();
  const [recorded, setRecorded] = useState<Record<string, { amount: number; count: number }>>({});
  const [declared, setDeclared] = useState<Record<string, string>>({});
  const [notes, setNotes] = useState("");
  const [result, setResult] = useState<Reconciliation | null>(null);
  const [history, setHistory] = useState<Reconciliation[]>([]);
  const [refreshing, setRefreshing] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    setRefreshing(true);
    const id = encodeURIComponent(merchant.id);
    const [d, h] = await Promise.allSettled([
      client.call<DailyReportSummary>(`/v1/pos/reports/daily?merchantId=${id}&date=${today}`),
      client.call<Reconciliation[]>(`/v1/pos/reconciliations?merchantId=${id}`),
    ]);
    if (d.status === "fulfilled") {
      const next: Record<string, { amount: number; count: number }> = {};
      for (const t of d.value.tenderMix) next[t.tenderType] = { amount: t.amountPesewas, count: t.count };
      setRecorded(next);
    }
    if (h.status === "fulfilled") {
      setHistory(h.value);
      const saved = h.value.find((r) => r.businessDate === today && r.branchId === null);
      if (saved) setResult(saved);
    }
    setRefreshing(false);
  }, [client, merchant.id, today]);

  useEffect(() => {
    void load();
  }, [load]);

  const tenders = DECLARABLE_TENDERS.filter(
    (t) => t === "CASH" || t === "EXTERNAL_MOMO" || (recorded[t]?.amount ?? 0) > 0 || (declared[t] ?? "") !== "",
  );

  async function save() {
    setError(null);
    const body: Record<string, number> = {};
    for (const t of DECLARABLE_TENDERS) {
      const raw = (declared[t] ?? "").trim();
      if (raw === "") {
        if ((recorded[t]?.amount ?? 0) > 0) {
          setError(`Enter your ${tenderLabel(t)} total.`);
          return;
        }
        continue;
      }
      const v = parseMoney(raw);
      if (v === null) {
        setError(`${tenderLabel(t)}: enter an amount such as 250.00`);
        return;
      }
      body[t] = v;
    }
    if (Object.keys(body).length === 0) {
      setError("Enter at least your counted cash.");
      return;
    }
    setBusy(true);
    try {
      const saved = await client.call<Reconciliation>("/v1/pos/reconciliations", {
        method: "POST",
        body: { merchantId: merchant.id, businessDate: today, declared: body, notes: notes.trim() || null },
      });
      setResult(saved);
      void load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <ScrollView
      style={styles.root}
      contentContainerStyle={styles.content}
      keyboardShouldPersistTaps="handled"
      refreshControl={<RefreshControl refreshing={refreshing} onRefresh={() => void load()} tintColor={colors.green} />}
    >
      <Text style={styles.title}>Check today&apos;s takings</Text>
      <Text style={styles.sub}>Enter what you actually hold. ELEPAY compares it with the sales it recorded for {today}.</Text>

      {error && (
        <View style={styles.errorBox}>
          <Text style={styles.errorText}>{error}</Text>
        </View>
      )}

      <View style={styles.card}>
        {tenders.map((t) => (
          <View key={t} style={{ marginBottom: spacing.md }}>
            <Text style={styles.label}>
              {tenderLabel(t)} <Text style={styles.meta}>· recorded {formatMoney(recorded[t]?.amount ?? 0)} ({recorded[t]?.count ?? 0})</Text>
            </Text>
            <TextInput
              style={styles.input}
              keyboardType="decimal-pad"
              placeholder={HINTS[t]}
              placeholderTextColor={colors.subtle}
              value={declared[t] ?? ""}
              onChangeText={(v) => setDeclared({ ...declared, [t]: v })}
            />
          </View>
        ))}
        <Text style={styles.label}>Notes (optional)</Text>
        <TextInput
          style={styles.input}
          placeholder={`e.g. ${getMobileConfig().currencySymbol.trim()}2 short, given as change`}
          placeholderTextColor={colors.subtle}
          maxLength={1000}
          value={notes}
          onChangeText={setNotes}
        />
        <Pressable style={[styles.primaryBtn, busy && { opacity: 0.6 }]} disabled={busy} onPress={() => void save()}>
          {busy ? <ActivityIndicator color="#fff" /> : <Text style={styles.primaryBtnText}>{result ? "Update end of day" : "Save end of day"}</Text>}
        </Pressable>
      </View>

      {result && (
        <View style={[styles.card, { borderColor: result.status === "MATCHED" ? colors.okBorder : colors.warnBorder }]}>
          <Text style={[styles.status, { color: result.status === "MATCHED" ? colors.ok : colors.warn }]}>
            {result.status === "MATCHED" ? "Everything matches" : `Difference: ${signed(result.varianceTotalPesewas)}`}
          </Text>
          {result.lines.map((l) => (
            <View key={l.tenderType} style={styles.row}>
              <Text style={styles.rowTitle}>{tenderLabel(l.tenderType)}</Text>
              <Text style={[styles.rowAmount, { color: l.variancePesewas === 0 ? colors.muted : l.variancePesewas < 0 ? colors.danger : colors.warn }]}>
                {signed(l.variancePesewas)}
              </Text>
            </View>
          ))}
          <Text style={styles.meta}>
            Recorded {formatMoney(result.recordedTotalPesewas)} · you hold {formatMoney(result.declaredTotalPesewas)}
            {result.revision > 1 ? ` · revision ${result.revision}` : ""}
          </Text>
        </View>
      )}

      <Text style={styles.section}>Recent days</Text>
      <View style={styles.card}>
        {history.length === 0 ? (
          <Text style={styles.meta}>No end-of-day checks yet.</Text>
        ) : (
          history.slice(0, 14).map((h) => (
            <View key={h.id} style={styles.row}>
              <Text style={styles.rowTitle}>{h.businessDate}</Text>
              <Text style={[styles.rowAmount, { color: h.status === "MATCHED" ? colors.ok : colors.warn }]}>
                {h.status === "MATCHED" ? "Matched" : signed(h.varianceTotalPesewas)}
              </Text>
            </View>
          ))
        )}
      </View>
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: colors.bg },
  content: { padding: spacing.md, paddingBottom: 40 },
  title: { fontSize: 20, fontWeight: "800", color: colors.ink },
  sub: { fontSize: 13, color: colors.muted, marginTop: 4, marginBottom: spacing.md },
  errorBox: {
    padding: 10, borderRadius: radius.sm, backgroundColor: colors.dangerBg,
    borderWidth: 1, borderColor: colors.dangerBorder, marginBottom: spacing.md,
  },
  errorText: { color: colors.danger, fontSize: 13, fontWeight: "600" },
  card: {
    backgroundColor: colors.surface, borderRadius: radius.md, borderWidth: 1, borderColor: colors.line,
    padding: spacing.md, marginBottom: spacing.md,
  },
  label: { fontSize: 14, fontWeight: "700", color: colors.ink, marginBottom: 6 },
  meta: { fontSize: 12, fontWeight: "500", color: colors.muted },
  input: {
    borderWidth: 1, borderColor: colors.lineStrong, borderRadius: radius.sm, paddingHorizontal: 12,
    paddingVertical: 10, fontSize: 16, color: colors.ink, backgroundColor: colors.surfaceAlt, marginBottom: spacing.sm,
  },
  primaryBtn: { backgroundColor: colors.green, paddingVertical: 14, borderRadius: radius.sm, alignItems: "center", marginTop: spacing.sm },
  primaryBtnText: { color: "#fff", fontSize: 15, fontWeight: "700" },
  status: { fontSize: 16, fontWeight: "800", marginBottom: spacing.sm },
  row: { flexDirection: "row", justifyContent: "space-between", paddingVertical: 8, borderTopWidth: 1, borderTopColor: colors.line },
  rowTitle: { fontSize: 14, fontWeight: "600", color: colors.ink },
  rowAmount: { fontSize: 14, fontWeight: "800" },
  section: { fontSize: 15, fontWeight: "800", color: colors.ink, marginBottom: spacing.sm },
});
