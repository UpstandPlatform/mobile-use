import { ArrowUpRight, Check, CodeXml, Smartphone } from "lucide-react"

import { buttonVariants } from "@/components/ui/button"

const guide = "https://github.com/UpstandPlatform/mobile-use/blob/main/docs/computer-use.md"

export function HeroScene({ releases }: { releases: string }) {
  return (
    <section className="hero-section">
      <div className="page-width hero-layout">
        <div className="hero-copy">
          <h1>Let agents use your phone</h1>
          <p className="hero-lede">
            Give Codex, Claude, and your own scripts access to Android or iPhone. Approve a session, let the agent act, and see the result on your screen.
          </p>
          <div className="hero-actions">
            <a className={buttonVariants({ size: "lg", className: "button-lime" })} href={releases}>
              Download mobile-use <ArrowUpRight data-icon="inline-end" aria-hidden="true" />
            </a>
            <a className="hero-secondary" href={guide}>
              Agent guide <ArrowUpRight aria-hidden="true" />
            </a>
          </div>
        </div>

        <figure id="demo" className="agent-demo" aria-labelledby="demo-caption">
          <header className="agent-demo__header">
            <span><CodeXml aria-hidden="true" /> MCP demo</span>
            <span><Smartphone aria-hidden="true" /> Android emulator</span>
          </header>
          <div className="agent-demo__body">
            <div className="agent-demo__transcript">
              <h2 id="demo-caption">Type into an Android app</h2>
              <ol>
                <li><span>Observe</span><code>computer_use</code></li>
                <li><span>Focus and type</span><code>click · wait · type</code></li>
                <li><span>Verify</span><code>Updated screenshot</code></li>
              </ol>
              <p className="agent-demo__confirmation"><Check aria-hidden="true" /> Field text verified</p>
            </div>
            <div className="agent-demo__device">
              <video
                aria-label="Android screen recording of mobile-use focusing and typing into a test app"
                controls
                playsInline
                preload="none"
                poster="/android-computer-use.webp"
                width={432}
                height={640}
              >
                <source src="/android-computer-use.mp4" type="video/mp4" />
                <track kind="captions" src="/android-computer-use.vtt" srcLang="en" label="English" />
                <a href="/android-computer-use.mp4">Watch the Android input demo</a>
              </video>
            </div>
          </div>
        </figure>
      </div>
    </section>
  )
}
