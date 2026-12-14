import Constants from "expo-constants";
import * as Device from "expo-device";
import * as Notifications from "expo-notifications";
import { Platform } from "react-native";
import type { ElepayClient } from "@elepay/mobile-core";

/** Android channel for sale and account alerts; must match `defaultChannel` in app.config.js. */
export const SALES_CHANNEL = "sales";
const APP_ID = "merchant-app";

// Show alerts while the app is open, too.
Notifications.setNotificationHandler({
  handleNotification: async () => ({
    shouldShowBanner: true,
    shouldShowList: true,
    shouldPlaySound: true,
    shouldSetBadge: false,
  }),
});

/**
 * Asks for notification permission, gets this phone's Firebase (FCM) token and registers it with ELEPAY
 * for the signed-in user and merchant. Returns the token, or null when push is not possible here.
 *
 * Android only for now: on Android the native device token IS the FCM token the server sends to. iOS
 * returns an APNs token instead, which needs the Firebase iOS SDK to exchange; iOS is skipped until then.
 */
/** True only when this build was made with google-services.json, i.e. Firebase push can work. */
export function isPushConfigured(): boolean {
  return Platform.OS === "android" && Boolean(Constants.expoConfig?.android?.googleServicesFile);
}

export async function registerForPush(client: ElepayClient, merchantId: string): Promise<string | null> {
  // Without Firebase in the build, do nothing at all: no permission prompt, no network call.
  if (!isPushConfigured() || !Device.isDevice) return null;

  await Notifications.setNotificationChannelAsync(SALES_CHANNEL, {
    name: "Sales and alerts",
    importance: Notifications.AndroidImportance.HIGH,
    lightColor: "#0A5838",
  });

  let { status } = await Notifications.getPermissionsAsync();
  if (status !== "granted") {
    ({ status } = await Notifications.requestPermissionsAsync());
  }
  if (status !== "granted") return null;

  // Throws if the build has no google-services.json (Firebase not configured).
  const { data: token } = await Notifications.getDevicePushTokenAsync();
  if (typeof token !== "string" || token.length < 20) return null;

  await sendToken(client, merchantId, token);
  return token;
}

async function sendToken(client: ElepayClient, merchantId: string, token: string): Promise<void> {
  await client.call("/v1/notifications/devices", {
    method: "POST",
    body: { token, platform: "android", appId: APP_ID, merchantId },
  });
}

/** Firebase can rotate the token; re-register whenever it changes. Returns an unsubscribe function. */
export function onPushTokenRefresh(client: ElepayClient, merchantId: string, onToken: (t: string) => void): () => void {
  if (!isPushConfigured()) return () => {};
  const sub = Notifications.addPushTokenListener(({ data }) => {
    if (typeof data !== "string" || data.length < 20) return;
    onToken(data);
    void sendToken(client, merchantId, data).catch(() => {});
  });
  return () => sub.remove();
}

/** Stops pushes to this phone for the user signing out. Best effort: sign-out must not wait on it. */
export async function unregisterPush(client: ElepayClient, token: string | null): Promise<void> {
  if (!token) return;
  try {
    await client.call(`/v1/notifications/devices?token=${encodeURIComponent(token)}`, { method: "DELETE" });
  } catch {
    // The server also drops tokens Firebase reports as unregistered.
  }
}
