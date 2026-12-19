export interface CodeProgress {
  emailVerified: boolean;
  smsVerified: boolean;
}

export const unverifiedCodes: CodeProgress = { emailVerified: false, smsVerified: false };

export function pendingSignInCodes(emailInput: string, smsInput: string, progress: CodeProgress) {
  const email = progress.emailVerified ? "" : emailInput.trim();
  const sms = progress.smsVerified ? "" : smsInput.trim();
  if (email && !/^\d{6}$/.test(email)) throw new Error("Enter the 6-digit email code.");
  if (sms && !/^\d{6}$/.test(sms)) throw new Error("Enter the 6-digit SMS code.");
  if (!email && !sms) {
    throw new Error(progress.emailVerified && progress.smsVerified
      ? "Both codes are already verified. Go back to start a new sign-in."
      : progress.emailVerified ? "Enter the 6-digit SMS code."
      : progress.smsVerified ? "Enter the 6-digit email code."
      : "Enter your email code, SMS code, or both.");
  }
  return { email, sms };
}

export function pendingSignInNotice(result: CodeProgress & { securityKeyRequired?: boolean }): string {
  if (result.securityKeyRequired) return "Both codes are verified. This account also requires a security key, which this app does not support.";
  if (result.emailVerified && !result.smsVerified) return "Email verified. Enter the SMS code when it arrives.";
  if (result.smsVerified && !result.emailVerified) return "SMS verified. Enter the email code when it arrives.";
  return "Sign-in did not complete. Go back to start again.";
}
