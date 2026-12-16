import React, { useEffect, useState } from "react";
import { Modal, Pressable, StyleSheet, Text, TextInput, View } from "react-native";
import { colors, radius, setCodePrompt, spacing, type CodePrompt } from "@elepay/mobile-core";

/** Asks for the code sent to this person's phone when a withdrawal needs an extra check. */
export function PaymentCheckPrompt() {
  const [ask, setAsk] = useState<(Parameters<CodePrompt>[0] & { resolve: (code: string | null) => void }) | null>(null);
  const [code, setCode] = useState("");

  useEffect(() => {
    setCodePrompt((request) => new Promise((resolve) => { setCode(""); setAsk({ ...request, resolve }); }));
    return () => setCodePrompt(null);
  }, []);

  const finish = (value: string | null) => { ask?.resolve(value); setAsk(null); };
  const ready = /^[0-9]{6}$/.test(code);
  return (
    <Modal visible={ask !== null} transparent animationType="fade" onRequestClose={() => finish(null)}>
      <View style={styles.backdrop}>
        <View style={styles.card}>
          <Text style={styles.title}>Confirm it is you</Text>
          <Text>We sent a code to {ask?.phone}. Check that the amount in the message is the one you are sending.</Text>
          {ask?.error ? <Text accessibilityRole="alert" style={styles.error}>{ask.error}</Text> : null}
          <TextInput accessibilityLabel="6-digit code" style={styles.input} value={code} onChangeText={setCode} keyboardType="number-pad" maxLength={6} autoFocus textContentType="oneTimeCode" autoComplete="sms-otp" />
          <Text style={styles.note}>Never give this code to anyone, including people who say they work for us.</Text>
          <Pressable accessibilityRole="button" disabled={!ready} style={[styles.button, !ready && styles.off]} onPress={() => finish(code)}><Text style={styles.buttonText}>Confirm</Text></Pressable>
          <Pressable accessibilityRole="button" style={styles.cancel} onPress={() => finish(null)}><Text>Cancel</Text></Pressable>
        </View>
      </View>
    </Modal>
  );
}

const styles = StyleSheet.create({
  backdrop: { flex: 1, justifyContent: "center", padding: spacing.lg, backgroundColor: "rgba(0,0,0,0.5)" },
  card: { backgroundColor: "#fff", borderRadius: radius.md, padding: spacing.lg, gap: 12 },
  title: { fontSize: 18, fontWeight: "700" },
  error: { color: "#b42318" },
  input: { borderWidth: 1, borderColor: "#999", borderRadius: radius.md, padding: 12, fontSize: 20, letterSpacing: 6 },
  note: { fontSize: 12, color: "#555" },
  button: { backgroundColor: colors.green, borderRadius: radius.md, padding: 14, alignItems: "center" },
  off: { opacity: 0.5 },
  buttonText: { color: "#fff", fontWeight: "700" },
  cancel: { padding: 12, alignItems: "center" },
});
