import { ipcInvoke, isTauriRuntime } from '$src/lib/ipc';

export type PlaybackMode = 'one_output' | 'together' | 'independent';

export type RemoteNowPlaying = {
  device: string;
  title: string;
  artist: string;
  album: string;
  videoId: string;
  artworkUrl: string;
  durationMs: number;
  positionMs: number;
  isPlaying: boolean;
  updatedAt: number;
  receivedAt: number;
  fetchedAt: number;
  hasTrack: boolean;
};

const MODE_KEY = 'lw_playback_mode';
/** A playing phone beacons every ~4s; anything older than this is not live. */
const PLAYING_STALE_MS = 60_000;
const PAUSED_STALE_MS = 15 * 60_000;
const BASE_INTERVAL_MS = 2_000;
const MAX_BACKOFF_MS = 30_000;

/**
 * Reads the phone's live now-playing beacon from the Hub (in-memory GET).
 *
 * - Never overlaps requests: a slow/unreachable Hub used to pile up polls.
 * - Hidden/minimised windows skip polling, and failures back off up to 30s so
 *   an offline PC does not burn a request every 2 seconds forever.
 * - A null response means "could not reach the Hub" (not signed in / offline),
 *   so the last known track is kept until it actually goes stale instead of
 *   flickering away on a single dropped poll.
 */
class RemotePlaybackStore {
  current = $state<RemoteNowPlaying | null>(null);
  mode = $state<PlaybackMode>('one_output');
  private timer: ReturnType<typeof setInterval> | null = null;
  private polling = false;
  private failures = 0;
  private lastPollAt = 0;

  start() {
    if (this.timer || !isTauriRuntime()) return;
    void this.loadMode();
    void this.poll();
    this.timer = setInterval(() => void this.tick(), BASE_INTERVAL_MS);
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', this.onVisibility);
    }
  }

  stop() {
    if (!this.timer) return;
    clearInterval(this.timer);
    this.timer = null;
    if (typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', this.onVisibility);
    }
  }

  private onVisibility = () => {
    if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
      this.failures = 0;
      void this.poll();
    }
  };

  private tick() {
    if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
    const backoff =
      this.failures === 0
        ? BASE_INTERVAL_MS
        : Math.min(MAX_BACKOFF_MS, BASE_INTERVAL_MS * 2 ** Math.min(this.failures, 4));
    if (Date.now() - this.lastPollAt < backoff - 100) return;
    void this.poll();
  }

  async loadMode() {
    const saved = await ipcInvoke<string | null>('prefs_get', { key: MODE_KEY }).catch(() => null);
    if (saved === 'one_output' || saved === 'together' || saved === 'independent') {
      this.mode = saved;
    }
  }

  setMode(mode: PlaybackMode) {
    this.mode = mode;
    void ipcInvoke('prefs_set_string', { key: MODE_KEY, value: mode });
  }

  private async poll() {
    if (this.polling) return;
    this.polling = true;
    this.lastPollAt = Date.now();
    try {
      const live = await ipcInvoke<Record<string, unknown> | null>('onyx_remote_now_playing');
      if (live === null || live === undefined) {
        // Could not reach the Hub (offline / not signed in yet). Keep whatever
        // is displayed until the staleness check below clears it, and back off.
        this.failures = Math.min(this.failures + 1, 5);
        this.dropIfStale();
        return;
      }
      if (live.hasTrack !== true || !String(live.title || '').trim()) {
        this.failures = 0;
        this.current = null;
        return;
      }
      const now = Date.now();
      const receivedAt = Number(live.receivedAt || 0) || now;
      const playing = live.isPlaying === true;
      const age = now - receivedAt;
      if ((playing && age > PLAYING_STALE_MS) || age > PAUSED_STALE_MS) {
        this.current = null;
        this.failures = 0;
        return;
      }
      this.failures = 0;
      this.apply(live, receivedAt);
    } catch {
      this.failures = Math.min(this.failures + 1, 5);
    } finally {
      this.polling = false;
    }
  }

  private dropIfStale() {
    const current = this.current;
    if (!current) return;
    const age = Date.now() - (current.receivedAt || current.fetchedAt);
    if ((current.isPlaying && age > PLAYING_STALE_MS) || age > PAUSED_STALE_MS) {
      this.current = null;
    }
  }

  private apply(source: Record<string, unknown>, receivedAt: number) {
    const next: RemoteNowPlaying = {
      device: String(source.deviceName || source.device || 'your phone'),
      title: String(source.title || ''),
      artist: String(source.artist || ''),
      album: String(source.album || ''),
      videoId: String(source.videoId || ''),
      artworkUrl: String(source.artworkUrl || ''),
      durationMs: Number(source.durationMs || 0),
      positionMs: Number(source.positionMs || 0),
      isPlaying: source.isPlaying === true,
      updatedAt: Number(source.updatedAt || 0),
      receivedAt,
      fetchedAt: Date.now(),
      hasTrack: true,
    };
    const prev = this.current;
    // Reuse the existing object when nothing changed so Svelte does not
    // re-render the dock every poll while the phone is idle/paused.
    if (
      prev &&
      prev.device === next.device &&
      prev.title === next.title &&
      prev.artist === next.artist &&
      prev.album === next.album &&
      prev.videoId === next.videoId &&
      prev.artworkUrl === next.artworkUrl &&
      prev.durationMs === next.durationMs &&
      prev.positionMs === next.positionMs &&
      prev.isPlaying === next.isPlaying &&
      prev.updatedAt === next.updatedAt &&
      prev.receivedAt === next.receivedAt
    ) {
      return;
    }
    this.current = next;
  }
}

export const remotePlaybackStore = new RemotePlaybackStore();
