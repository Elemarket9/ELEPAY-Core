const fs = require("fs");
const path = require("path");
const { withElepayEnvConfig } = require("../shared/expoConfig.cjs");

/**
 * Adds Firebase push notifications and environment-driven config on top of app.json.
 *
 * The Firebase config files are NOT committed (this repository is public). Provide them either
 *  - locally: put google-services.json (Android) / GoogleService-Info.plist (iOS) next to this file, or
 *  - on EAS Build: upload them as file environment variables named GOOGLE_SERVICES_JSON and
 *    GOOGLE_SERVICE_INFO_PLIST (`eas env:create --type file ...`); EAS passes their paths here.
 */
function firebaseFile(envVar, fileName) {
  if (process.env[envVar]) return process.env[envVar];
  const local = path.join(__dirname, fileName);
  return fs.existsSync(local) ? `./${fileName}` : undefined;
}

module.exports = ({ config }) => {
  const base = withElepayEnvConfig(config);
  const googleServicesFile = firebaseFile("GOOGLE_SERVICES_JSON", "google-services.json");
  const googleServiceInfo = firebaseFile("GOOGLE_SERVICE_INFO_PLIST", "GoogleService-Info.plist");
  return {
    ...base,
    android: {
      ...base.android,
      ...(googleServicesFile ? { googleServicesFile } : {}),
      permissions: [...((base.android && base.android.permissions) || []), "POST_NOTIFICATIONS"],
    },
    ios: {
      ...base.ios,
      ...(googleServiceInfo ? { googleServicesFile: googleServiceInfo } : {}),
    },
    plugins: [
      ...(base.plugins || []),
      ["expo-notifications", { color: "#0A5838", defaultChannel: "sales" }],
    ],
  };
};
