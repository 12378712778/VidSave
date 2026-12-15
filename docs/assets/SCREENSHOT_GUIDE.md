# VidSave Real-Device Screenshot Guide

Drop **3 real-device Android screenshots** into `docs/assets/` to showcase VidSave's end-to-end workflow right beneath the hero banner in `README.md`. Real UI proof is the single highest-leverage visual signal for GitHub Star conversion.

## Required Files

| Filename | Screen to Capture | What to Highlight |
| :--- | :--- | :--- |
| `docs/assets/screen-sniff.png` | **WebView Sniffer / Media Detection** | In-app browser with detected HLS/MP4 stream list expanded (show clean resolution/bitrate tags and one-tap download CTA). |
| `docs/assets/screen-download.png` | **Active Multi-Pool Download Manager** | Live download queue showing concurrent HLS segment progress, real-time throughput (MB/s), and completed remuxed items. |
| `docs/assets/screen-vault.png` | **VSE3 Encrypted Vault / Media3 Player** | Unlocked private vault grid or in-app Media3/ExoPlayer playback screen illustrating fail-closed AES-256-GCM protection. |

## Capture Checklist (For Maximum Polish)

- **Consistent Theme & Aspect Ratio**: Capture all 3 screenshots on the same Android device (or emulator) in **Dark Mode** at standard portrait ratio (`9:19.5` or `9:20`), PNG format, crisp native resolution (resize width to ~`720px`–`900px` to keep repo size fast).
- **Clean Status Bar**: Use Android Demo Mode (full battery, clean clock, no cluttered notification icons) before snapping.
- **Zero Private Data**: Use public, copyright-safe sample videos (e.g., Big Buck Bunny / Tears of Steel / public Creative Commons HLS streams). Verify no personal URLs, cookies, emails, or account handles appear on screen.

## Ready-to-Uncomment README Markdown Snippet

Once all 3 PNGs are committed under `docs/assets/`, uncomment and paste the following block directly into `README.md`:

```markdown
## Screenshots

<p align="center">
  <table>
    <tr>
      <td align="center" width="33%">
        <img src="docs/assets/screen-sniff.png" width="260" alt="VidSave WebView Sniffer" /><br />
        <sub><b>1. Live Stream Sniffing</b><br />Automatic HLS/MP4 detection</sub>
      </td>
      <td align="center" width="33%">
        <img src="docs/assets/screen-download.png" width="260" alt="VidSave Multi-Pool Downloader" /><br />
        <sub><b>2. Multi-Pool &amp; 403 Self-Healing</b><br />Concurrent HLS + lossless remux</sub>
      </td>
      <td align="center" width="33%">
        <img src="docs/assets/screen-vault.png" width="260" alt="VidSave VSE3 Encrypted Vault" /><br />
        <sub><b>3. Fail-Closed VSE3 Vault</b><br />AES-256-GCM + Media3 playback</sub>
      </td>
    </tr>
  </table>
</p>
```
