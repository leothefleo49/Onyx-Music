<script lang="ts">
  import { onMount } from 'svelte';
  import { ipcInvoke, isTauriRuntime } from '$src/lib/ipc';
  import { featuresStore } from '$src/state/features.svelte';
  import { libraryStore } from '$src/state/library.svelte';
  import Buttons from '$src/ui/components/Buttons.svelte';
  import Input from '$src/ui/components/Input.svelte';
  import Switch from '$src/ui/components/Switch.svelte';
  import WaveIcon from '$src/ui/theme/WaveIcon.svelte';

  type OnyxDevice = {
    id: string;
    name: string;
    platform: string;
    createdAt: number;
    lastSeenAt: number;
  };

  type OnyxStatus = {
    baseUrl: string;
    signedIn: boolean;
    accountName: string;
    username: string;
    deviceName: string;
    lastSyncAt: number;
    cursor: number;
    syncMusic: boolean;
    wifiOnly: boolean;
    enabled: boolean;
    syncing: boolean;
    message: string;
    error: string | null;
    pendingDownloads: number;
    devices: OnyxDevice[];
  };

  type PairInfo = {
    code: string;
    expiresAt: number;
    urls: string[];
    pairUri: string;
  };

  const EMPTY: OnyxStatus = {
    baseUrl: '',
    signedIn: false,
    accountName: '',
    username: '',
    deviceName: '',
    lastSyncAt: 0,
    cursor: 0,
    syncMusic: true,
    wifiOnly: true,
    enabled: true,
    syncing: false,
    message: '',
    error: null,
    pendingDownloads: 0,
    devices: [],
  };

  let status = $state<OnyxStatus>({ ...EMPTY });
  let baseUrl = $state('http://127.0.0.1:3769');
  let username = $state('');
  let password = $state('');
  let displayName = $state('');
  let pairCode = $state('');
  let createAccount = $state(false);
  let busy = $state(false);
  let error = $state('');
  let pair = $state<PairInfo | null>(null);
  let copied = $state<string | null>(null);
  type PlaybackMode = 'one_output' | 'together' | 'independent';
  let playbackMode = $state<PlaybackMode>('one_output');

  let timer: ReturnType<typeof setInterval> | null = null;

  onMount(() => {
    if (!isTauriRuntime()) return;
    void refresh();
    void loadPlaybackMode();
    timer = setInterval(() => void refresh(), 3000);
    return () => {
      if (timer) clearInterval(timer);
    };
  });

  async function refresh() {
    try {
      const next = await ipcInvoke<OnyxStatus>('onyx_status');
      if (next) {
        const pulledSomething = next.lastSyncAt !== status.lastSyncAt && next.lastSyncAt > 0;
        status = next;
        if (!baseUrl.trim() && next.baseUrl) baseUrl = next.baseUrl;
        if (pulledSomething) void libraryStore.loadLocalStorage();
      }
    } catch {
      // The settings page can open before the backend is ready; next poll retries.
    }
  }

  async function loadPlaybackMode() {
    const saved = await ipcInvoke<string | null>('prefs_get', { key: 'lw_playback_mode' }).catch(
      () => null
    );
    if (saved === 'one_output' || saved === 'together' || saved === 'independent') {
      playbackMode = saved;
    }
  }

  function setPlaybackMode(mode: PlaybackMode) {
    playbackMode = mode;
    void ipcInvoke('prefs_set_string', { key: 'lw_playback_mode', value: mode });
  }

  function relative(epoch: number): string {
    if (!epoch) return 'never';
    const delta = Date.now() - epoch;
    if (delta < 60_000) return 'just now';
    if (delta < 3_600_000) return `${Math.floor(delta / 60_000)}m ago`;
    if (delta < 86_400_000) return `${Math.floor(delta / 3_600_000)}h ago`;
    return new Date(epoch).toLocaleString();
  }

  async function submit() {
    if (busy) return;
    const server = baseUrl.trim();
    const user = username.trim();
    if (!server || !user || password.length < 8) {
      error = 'Enter the Hub address, username and a password of at least 8 characters.';
      return;
    }
    busy = true;
    error = '';
    try {
      const next = createAccount
        ? await ipcInvoke<OnyxStatus>('onyx_register', {
            baseUrl: server,
            username: user,
            password,
            displayName: displayName.trim() || user,
          })
        : await ipcInvoke<OnyxStatus>('onyx_login', {
            baseUrl: server,
            username: user,
            password,
          });
      if (next) status = next;
      password = '';
      featuresStore.showToast({
        title: createAccount ? 'Onyx account created' : 'Signed in to Onyx Hub',
        severity: 'success',
      });
    } catch (err) {
      error = err instanceof Error ? err.message : String(err);
    } finally {
      busy = false;
    }
  }

  async function pairWithCode() {
    if (busy) return;
    busy = true;
    error = '';
    try {
      const next = await ipcInvoke<OnyxStatus>('onyx_pair_claim', {
        baseUrl: baseUrl.trim(),
        code: pairCode,
      });
      if (next) status = next;
      pairCode = '';
      featuresStore.showToast({ title: 'This PC is paired', severity: 'success' });
    } catch (err) {
      error = err instanceof Error ? err.message : String(err);
    } finally {
      busy = false;
    }
  }

  async function quickPair() {
    if (busy) return;
    busy = true;
    error = '';
    try {
      const next = await ipcInvoke<OnyxStatus>('onyx_quick_pair');
      if (next) status = next;
      featuresStore.showToast({ title: 'Quick-paired this PC', severity: 'success' });
    } catch (err) {
      error = err instanceof Error ? err.message : String(err);
    } finally {
      busy = false;
    }
  }

  async function syncNow() {
    if (busy) return;
    busy = true;
    try {
      const next = await ipcInvoke<OnyxStatus>('onyx_sync_now');
      if (next) status = next;
      featuresStore.showToast({ title: 'Onyx sync complete', severity: 'success' });
    } catch (err) {
      featuresStore.showToast({
        title: 'Onyx sync failed',
        subtitle: err instanceof Error ? err.message : String(err),
        severity: 'warning',
      });
    } finally {
      busy = false;
    }
  }

  async function signOut() {
    if (busy) return;
    busy = true;
    try {
      await ipcInvoke('onyx_sign_out');
      await refresh();
      featuresStore.showToast({ title: 'Signed out of Onyx Hub', severity: 'info' });
    } finally {
      busy = false;
    }
  }

  async function toggleMusic(enabled: boolean) {
    status.syncMusic = enabled;
    await ipcInvoke('onyx_set_sync_music', { enabled });
    await refresh();
  }

  async function toggleWifi(enabled: boolean) {
    status.wifiOnly = enabled;
    await ipcInvoke('onyx_set_wifi_only', { enabled });
    await refresh();
  }

  async function toggleEnabled(enabled: boolean) {
    status.enabled = enabled;
    await ipcInvoke('onyx_set_enabled', { enabled });
    await refresh();
  }

  async function showPair() {
    try {
      pair = await ipcInvoke<PairInfo>('onyx_pair_start');
    } catch (err) {
      featuresStore.showToast({
        title: 'Could not start pairing',
        subtitle: err instanceof Error ? err.message : String(err),
        severity: 'warning',
      });
    }
  }

  async function copyPhoneAddress(address: string) {
    if (!address) return;
    try {
      await navigator.clipboard.writeText(address);
      copied = address;
      setTimeout(() => {
        if (copied === address) copied = null;
      }, 1600);
    } catch {
      // Clipboard permission is optional.
    }
  }
</script>

{#if !isTauriRuntime()}
  <p class="text-[12.5px] text-[var(--lw-text-secondary)]">
    Onyx Hub sync is available in the Windows desktop app. The browser preview cannot reach the local Hub.
  </p>
{:else if !status.signedIn}
  <div class="space-y-3">
    <p class="text-[12.5px] leading-relaxed text-[var(--lw-text-secondary)]">
      Create one private Onyx account on this PC. The same account signs in on your phone and keeps playlists,
      settings, stats and downloaded music in sync — no subscription and no cloud service.
    </p>
    <div class="grid gap-2">
      <Input bind:value={baseUrl} placeholder="http://127.0.0.1:3769" ariaLabel="Onyx Hub address" />
      <Input bind:value={username} placeholder="Username" ariaLabel="Onyx username" />
      {#if createAccount}
        <Input bind:value={displayName} placeholder="Display name (optional)" ariaLabel="Display name" />
      {/if}
      <Input
        bind:value={password}
        type="password"
        placeholder="Password (at least 8 characters)"
        ariaLabel="Onyx password"
        onkeydown={(e) => {
          if (e.key === 'Enter') void submit();
        }}
      />
    </div>
    {#if error}
      <p class="text-[12px] text-[var(--lw-danger)]">{error}</p>
    {/if}
    <div class="flex flex-wrap items-center gap-2">
      <Buttons variant="primary" size="sm" disabled={busy} onclick={() => void submit()}>
        {busy ? 'Connecting…' : createAccount ? 'Create Onyx account' : 'Sign in'}
      </Buttons>
      <Buttons variant="ghost" size="sm" onclick={() => (createAccount = !createAccount)}>
        {createAccount ? 'I already have an account' : 'Create a new account'}
      </Buttons>
    </div>
    <p class="text-[11.5px] leading-relaxed text-[var(--lw-text-tertiary)]">
      The Hub address is the PC running Onyx. Keep <span class="font-mono">http://127.0.0.1:3769</span> on this
      PC; other devices use this PC's Wi-Fi address (shown after sign-in).
    </p>

    <div class="border-t border-[var(--lw-border)] pt-3">
      <div class="text-[13px] font-semibold">Already have an Onyx account?</div>
      <p class="mt-1 text-[12px] leading-relaxed text-[var(--lw-text-secondary)]">
        Pair this PC from a PC, Quest or Android. Enter the Hub address and the 8-digit code shown on
        the other device, or use Quick pair when both are on the same Wi-Fi.
      </p>
      <div class="mt-2 flex flex-wrap items-center gap-2">
        <div class="min-w-[150px] flex-1">
          <Input bind:value={pairCode} placeholder="8-digit pairing code" ariaLabel="Pairing code" />
        </div>
        <Buttons variant="secondary" size="sm" disabled={busy || pairCode.trim().length < 8} onclick={() => void pairWithCode()}>
          Pair with code
        </Buttons>
        <Buttons variant="ghost" size="sm" disabled={busy} onclick={() => void quickPair()}>
          Quick pair nearby
        </Buttons>
      </div>
    </div>
  </div>
{:else}
  <div class="space-y-4">
    <div class="flex items-center gap-2.5">
      <WaveIcon name="cloud" size={18} />
      <div class="min-w-0 flex-1">
        <div class="truncate text-[13.5px] font-semibold">
          {status.accountName || status.username}
        </div>
        <div class="truncate text-[12px] text-[var(--lw-text-secondary)]">
          @{status.username} · {status.baseUrl}
        </div>
      </div>
      <Buttons variant="secondary" size="sm" disabled={busy} onclick={() => void syncNow()}>
        {busy ? 'Syncing…' : 'Sync now'}
      </Buttons>
    </div>

    <div class="rounded-[14px] border border-[var(--lw-border)] bg-[var(--lw-surface)] px-3.5 py-3">
      <div class="flex items-center gap-2 text-[12.5px]">
        <span
          class="h-2 w-2 rounded-full"
          style:background={status.error ? 'var(--lw-danger)' : status.syncing ? 'var(--lw-accent)' : 'var(--lw-success)'}
        ></span>
        <span class="min-w-0 flex-1 truncate">
          {status.error || status.message || (status.lastSyncAt ? `Last synced ${relative(status.lastSyncAt)}` : 'Ready to sync')}
        </span>
        <span class="text-[11.5px] text-[var(--lw-text-tertiary)]">
          {status.devices.length} {status.devices.length === 1 ? 'device' : 'devices'}
        </span>
      </div>
    </div>

    <div class="rounded-[14px] border border-[var(--lw-border)] bg-[var(--lw-surface)] px-3.5 py-3">
      <div class="text-[13.5px] font-semibold">Playback across devices</div>
      <p class="mt-1 text-[12px] leading-relaxed text-[var(--lw-text-secondary)]">
        One output keeps the phone playing and shows its paused or playing track in the PC dock.
        Both adds a Play here button. Separate keeps each device independent.
      </p>
      <div class="mt-2 flex flex-wrap gap-2">
        {#each [
          { key: 'one_output', label: 'One output' },
          { key: 'together', label: 'Together' },
          { key: 'independent', label: 'Separate' },
        ] as option (option.key)}
          <button
            type="button"
            onclick={() => setPlaybackMode(option.key as PlaybackMode)}
            class="cursor-pointer rounded-[8px] border px-3 py-1.5 text-[12px] font-semibold {playbackMode === option.key
              ? 'border-[var(--lw-accent)] bg-[var(--lw-accent)] text-[var(--lw-on-accent)]'
              : 'border-[var(--lw-outline)] text-[var(--lw-text-secondary)]'}"
          >
            {option.label}
          </button>
        {/each}
      </div>
    </div>

    <div class="flex items-center justify-between gap-3 py-1">
      <div class="min-w-0 flex-1">
        <div class="text-[13.5px] font-semibold">Sync this PC</div>
        <div class="text-[12px] text-[var(--lw-text-secondary)]">
          Playlists, settings and metadata across Onyx on every device
        </div>
      </div>
      <Switch label="Sync this PC" checked={status.enabled} onchange={(v) => void toggleEnabled(v)} />
    </div>

    <div class="flex items-center justify-between gap-3 py-1">
      <div class="min-w-0 flex-1">
        <div class="text-[13.5px] font-semibold">Sync music files</div>
        <div class="text-[12px] text-[var(--lw-text-secondary)]">
          Upload downloads here and fetch music saved on your phone
        </div>
      </div>
      <Switch label="Sync music files" checked={status.syncMusic} onchange={(v) => void toggleMusic(v)} />
    </div>

    <div class="flex items-center justify-between gap-3 py-1">
      <div class="min-w-0 flex-1">
        <div class="text-[13.5px] font-semibold">Wi-Fi only on the phone</div>
        <div class="text-[12px] text-[var(--lw-text-secondary)]">
          The phone waits for Wi-Fi before uploading or downloading music (this PC is always fine)
        </div>
      </div>
      <Switch label="Wi-Fi only" checked={status.wifiOnly} onchange={(v) => void toggleWifi(v)} />
    </div>

    <div class="flex flex-wrap items-center gap-2 border-t border-[var(--lw-border)] pt-3">
      <Buttons variant="secondary" size="sm" onclick={() => void showPair()}>
        Pair another device
      </Buttons>
      <Buttons variant="ghost" size="sm" disabled={busy} onclick={() => void signOut()}>
        Sign out
      </Buttons>
    </div>

    {#if pair}
      <div class="rounded-[14px] border border-[var(--lw-border)] bg-[var(--lw-surface)] p-3.5">
        <div class="text-[13px] font-semibold">Pair another device</div>
        <p class="mt-1 text-[12px] leading-relaxed text-[var(--lw-text-secondary)]">
          On another PC, Quest or Android open Settings → Onyx Account & Sync and use one of these addresses:
        </p>
        <div class="mt-2 space-y-1.5">
          {#each (pair.urls.length ? pair.urls : [status.baseUrl]).filter(Boolean) as address}
            <div class="flex items-center gap-2">
              <code class="min-w-0 flex-1 truncate rounded-[8px] bg-[var(--lw-surface-raised)] px-2 py-1.5 text-[12px]">
                {address}
              </code>
              <Buttons variant="ghost" size="sm" onclick={() => void copyPhoneAddress(address)}>
                {copied === address ? 'Copied' : 'Copy'}
              </Buttons>
            </div>
          {/each}
        </div>
        <p class="mt-2 text-[12px] leading-relaxed text-[var(--lw-text-secondary)]">
          On the phone, open <span class="font-semibold">Pair with code</span> and enter only this code:
          <span class="font-mono text-[14px] font-bold text-[var(--lw-text-primary)]">{pair.code}</span>.
          The phone finds this Hub automatically, even away from home. The addresses above are fallbacks
          if you prefer to type one. Valid for 10 minutes.
        </p>
      </div>
    {/if}

    {#if status.devices.length > 0}
      <div class="space-y-1.5 border-t border-[var(--lw-border)] pt-3">
        <div class="text-[12px] font-semibold uppercase tracking-[0.08em] text-[var(--lw-text-tertiary)]">
          Devices
        </div>
        {#each status.devices as device (device.id)}
          <div class="flex items-center gap-2 py-0.5 text-[12.5px]">
            <WaveIcon name="sync" size={14} />
            <span class="min-w-0 flex-1 truncate">
              {device.name}{device.name === status.deviceName ? ' (this PC)' : ''}
            </span>
            <span class="text-[11.5px] text-[var(--lw-text-tertiary)]">{relative(device.lastSeenAt)}</span>
          </div>
        {/each}
      </div>
    {/if}
  </div>
{/if}
