type CodeSubmission =
  | { error: string }
  | { email: string; sms: string };

/** Allow saving either code while the other message is still on its way. */
export function verificationCodeSubmission(
  emailCode: string, smsCode: string, emailVerified: boolean, smsVerified: boolean,
): CodeSubmission {
  const email = emailVerified ? "" : emailCode.trim();
  const sms = smsVerified ? "" : smsCode.trim();
  if (!email && !sms) {
    return { error: emailVerified ? "Enter the 6-digit SMS code."
      : smsVerified ? "Enter the 6-digit email code."
      : "Enter your email code, SMS code, or both." };
  }
  if (email && !/^\d{6}$/.test(email)) return { error: "Enter the 6-digit code sent to your email." };
  if (sms && !/^\d{6}$/.test(sms)) return { error: "Enter the 6-digit code sent via SMS." };
  return { email, sms };
}
