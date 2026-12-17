import { IconChefHat, IconKey, IconMonitor, IconQrCode, IconWallet } from "./ui/Icons";
import { config } from "./config";
import "./public-portal.css";

const workspaces = [
  { href: "/app", title: "Customer Wallet", detail: "Send money or see your wallet activity.", Icon: IconWallet },
  { href: "/merchant", title: "Merchant & POS", detail: "Collect payments and manage your business.", Icon: IconMonitor },
  { href: "/kitchen", title: "Kitchen Display", detail: "View and update restaurant orders.", Icon: IconChefHat },
  { href: "/developer", title: "Developer API", detail: "Build with the API, test keys and webhooks.", Icon: IconKey },
];

export function PublicPortal() {
  return (
    <main className="portal-home">
      <div className="portal-intro">
        <p className="portal-kicker">{config.brandName}</p>
        <h1>Pay or open your workspace.</h1>
        <p>Pay a business with its merchant code, or go straight to the tools you use.</p>
      </div>
      <div className="portal-home-grid">
        <section className="portal-panel" aria-labelledby="pay-merchant">
          <p className="portal-kicker">Make a payment</p>
          <h2 id="pay-merchant">Pay a merchant</h2>
          <p className="portal-muted">Choose mobile money, card, GhQR, or wallet after you open the checkout.</p>
          <form onSubmit={e => {
            e.preventDefault();
            const code = new FormData(e.currentTarget).get("code");
            if (typeof code === "string" && /^[0-9]{6}$/.test(code)) window.location.assign("/pay/m/" + code);
          }}>
            <label htmlFor="portal-merchant-code">Merchant code</label>
            <input id="portal-merchant-code" name="code" className="mono" inputMode="numeric"
              pattern="[0-9]{6}" minLength={6} maxLength={6} placeholder="123456"
              aria-describedby="merchant-code-help" required />
            <p id="merchant-code-help" className="portal-hint">Enter the six-digit code shared by the business.</p>
            <button type="submit" className="portal-pay"><IconQrCode size={17} aria-hidden="true" />Continue to payment</button>
          </form>
        </section>
        <section className="portal-panel" aria-labelledby="portal-tools">
          <p className="portal-kicker">For customers and businesses</p>
          <h2 id="portal-tools">Open a workspace</h2>
          <ul className="portal-workspaces">
            {workspaces.map(({ href, title, detail, Icon }) => (
              <li key={href}><a href={href}>
                <span className="portal-workspace-icon" aria-hidden="true"><Icon size={19} /></span>
                <span><strong>{title}</strong><span>{detail}</span></span>
                <span className="portal-arrow" aria-hidden="true">›</span>
              </a></li>
            ))}
          </ul>
        </section>
      </div>
      <p className="portal-staff"><a href="/help">Help centre and service status</a></p>
      <p className="portal-staff">ELEPAY staff: <a href="/ops">Open Operations</a></p>
    </main>
  );
}
