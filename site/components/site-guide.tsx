// Server-rendered product text under the live dashboard. The dashboard's numbers arrive client-side, so before this
// section a crawler saw ~170 words and Search Console indexed 0 of 2 URLs (2026-11-30). Plain HTML, no client JS.
import { PLAY_URL, REPO_URL } from "@/lib/telemetry";

const SITE_URL = "https://droidputer.vercel.app";

const FAQ: { q: string; a: string }[] = [
  {
    q: "What hardware do I need?",
    a: "An Android phone with USB-OTG, an ESP32-S3 board with native USB (a bare ESP32-S3 dev board, an M5Stack StampS3, or a Cardputer / Cardputer ADV), and a USB cable that carries data, not only charge.",
  },
  {
    q: "Does the app run on the phone?",
    a: "No. The ESP32-S3 runs the app. Droidputer mirrors its screen to the phone over USB and sends the phone's keyboard and GPS back to the board. The phone adds no computation.",
  },
  {
    q: "Which apps work?",
    a: "Open-source Cardputer apps that build against Droidputer's display and keyboard shim, rebuilt on demand from their GitHub source, plus prebuilt firmware from the LauncherHub / M5Burner catalog. Each app shows community verdicts: works or broken, by board.",
  },
  {
    q: "The phone says no board was found. What now?",
    a: "Use a data cable (many cables only charge), check that OTG is turned on in the phone's settings, and if the board still does not appear, hold its BOOT button while plugging it in, then flash again.",
  },
  {
    q: "Is it free and open source?",
    a: "Yes. The Android app and the firmware shim are MIT licensed on GitHub, and the app is free on Google Play.",
  },
];

const JSON_LD = {
  "@context": "https://schema.org",
  "@graph": [
    {
      "@type": "SoftwareApplication",
      name: "Droidputer",
      operatingSystem: "Android 8.0+",
      applicationCategory: "DeveloperApplication",
      description:
        "Run open-source Cardputer and ESP32-S3 apps on an Android phone over USB-OTG: the phone is the screen, keyboard, GPS and flasher.",
      url: SITE_URL,
      downloadUrl: PLAY_URL,
      license: "https://opensource.org/licenses/MIT",
      codeRepository: REPO_URL,
      offers: { "@type": "Offer", price: "0", priceCurrency: "USD" },
    },
    {
      "@type": "FAQPage",
      mainEntity: FAQ.map(({ q, a }) => ({ "@type": "Question", name: q, acceptedAnswer: { "@type": "Answer", text: a } })),
    },
  ],
};

export function SiteGuide() {
  return (
    <section className="site-guide" aria-labelledby="site-guide-title">
      <script type="application/ld+json" dangerouslySetInnerHTML={{ __html: JSON.stringify(JSON_LD) }} />
      <h2 id="site-guide-title">Run Cardputer apps on your Android phone</h2>
      <p>
        Droidputer turns an Android phone into the screen, keyboard, GPS and flasher of an ESP32-S3. Plug the board into
        the phone with a USB-OTG cable, pick an app from the catalog, and Droidputer builds it, flashes it from the phone
        and shows it live: the board runs the code, the phone draws its pixels and types for it.
      </p>
      <div className="site-guide-steps">
        <article>
          <h3>1. Plug in</h3>
          <p>Connect an ESP32-S3 board to the phone over USB-OTG with a data cable. No computer needed.</p>
        </article>
        <article>
          <h3>2. Pick an app</h3>
          <p>
            Browse open-source Cardputer apps and LauncherHub firmware. Apps are rebuilt on demand from GitHub against a
            small display and keyboard shim.
          </p>
        </article>
        <article>
          <h3>3. Flash and play</h3>
          <p>The phone flashes the board, then mirrors its screen and forwards keys and GPS while the app runs.</p>
        </article>
      </div>
      <h3>Frequently asked questions</h3>
      <dl className="site-guide-faq">
        {FAQ.map(({ q, a }) => (
          <div key={q}>
            <dt>{q}</dt>
            <dd>{a}</dd>
          </div>
        ))}
      </dl>
      <p className="site-guide-links">
        <a href={PLAY_URL}>Get Droidputer on Google Play</a> · <a href={REPO_URL}>Source code on GitHub</a> ·{" "}
        <a href="https://esp-atlas.com/firmware/droidputter">Droidputer on esp-atlas</a>
      </p>
    </section>
  );
}
