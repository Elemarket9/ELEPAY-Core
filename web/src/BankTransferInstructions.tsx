import { useEffect, useState } from "react";
import { formatMoney } from "./money";
import { IconCopy } from "./ui/Icons";

export interface BankInstructions {
  bankName: string;
  accountName: string;
  accountNumber: string;
  expiresAt: string;
}

type InstructionState = "preparing" | "ready" | "expired";

/** The time only controls display of payment instructions. The API alone confirms payment. */
export function bankInstructionState(instructions: BankInstructions | null | undefined, now: number): InstructionState {
  const expiresAt = typeof instructions?.expiresAt === "string" ? Date.parse(instructions.expiresAt) : NaN;
  if (!instructions || !Number.isFinite(expiresAt) || typeof instructions.bankName !== "string"
      || !instructions.bankName.trim() || typeof instructions.accountName !== "string"
      || !instructions.accountName.trim() || typeof instructions.accountNumber !== "string"
      || !/^\d{6,34}$/.test(instructions.accountNumber)) {
    return "preparing";
  }
  return expiresAt > now ? "ready" : "expired";
}

export function TemporaryBankTransfer({
  instructions, total, currency, reference,
}: {
  instructions?: BankInstructions | null;
  total: number;
  currency: string;
  reference: string;
}) {
  const [, setClock] = useState(0);
  const [copyMessage, setCopyMessage] = useState("");
  const expiresAt = instructions?.expiresAt;
  const accountNumber = instructions?.accountNumber;
  useEffect(() => {
    setCopyMessage("");
  }, [accountNumber]);
  useEffect(() => {
    if (!expiresAt) return;
    const deadline = Date.parse(expiresAt);
    if (!Number.isFinite(deadline)) return;
    let timer: ReturnType<typeof setTimeout> | undefined;
    function update() {
      clearTimeout(timer);
      setClock(c => c + 1);
      const remaining = deadline - Date.now();
      if (remaining > 0) timer = setTimeout(update, Math.min(remaining, 2_147_483_647));
    }
    update();
    document.addEventListener("visibilitychange", update);
    return () => {
      clearTimeout(timer);
      document.removeEventListener("visibilitychange", update);
    };
  }, [expiresAt]);

  const state = bankInstructionState(instructions, Date.now());
  if (!instructions || state === "preparing") {
    return <p className="small" role="status">No active bank details to show. Check payment status before sending any money.</p>;
  }
  if (state === "expired") {
    return <div className="notice warn" role="status">
      <strong>Transfer window ended. Don’t send money to this account.</strong>
      <span className="small">If you already sent money, check payment status. Don’t send a second transfer.</span>
    </div>;
  }

  async function copyAccountNumber() {
    if (!accountNumber || bankInstructionState(instructions, Date.now()) !== "ready") return;
    try {
      await navigator.clipboard.writeText(accountNumber);
      setCopyMessage("Account number copied.");
    } catch {
      setCopyMessage("Could not copy automatically. Select the account number to copy it.");
    }
  }

  return (
    <section className="checkout-summary-box bank-transfer-details" style={{ textAlign: "left", margin: "0.75rem 0" }} aria-label="One-time bank transfer details">
      <p className="small" style={{ marginTop: 0 }}>
        Send exactly <strong>{formatMoney(total, currency)}</strong> from your bank app before the account expires.
        Use these details for this checkout only.
      </p>
      <dl>
        <div><dt>Bank</dt><dd>{instructions.bankName}</dd></div>
        <div><dt>Account name</dt><dd>{instructions.accountName}</dd></div>
        <div><dt>Account number</dt><dd className="mono">{instructions.accountNumber}</dd></div>
        <div><dt>Checkout reference</dt><dd className="mono">{reference}</dd></div>
        <div>
          <dt>Account expires</dt>
          <dd><time dateTime={instructions.expiresAt}>{new Date(instructions.expiresAt).toLocaleString()}</time></dd>
        </div>
      </dl>
      <button type="button" className="secondary small" onClick={() => void copyAccountNumber()}>
        <IconCopy size={15} /> Copy account number
      </button>
      <p className="small muted" aria-live="polite">{copyMessage}</p>
      <p className="small muted" style={{ marginBottom: 0 }}>
        Wait for confirmation after sending the transfer. Don’t pay again while it’s pending.
      </p>
    </section>
  );
}
