import { featuresStore } from '$src/state/features.svelte';
import { libraryStore } from '$src/state/library.svelte';
import { playerStore } from '$src/state/player.svelte';
import type { Track } from '$src/state/types';

export function playTrackNow(track: Track, list?: Track[]) {
  playerStore.playTrack(track, list);
}

export function playTrackRadio(track: Track, sourceLabel = 'Radio') {
  playerStore.playRadio(track, sourceLabel);
}

export function playTrackNext(track: Track) {
  playerStore.playNext(track);
  featuresStore.showToast({ title: 'Playing next', subtitle: track.title, severity: 'info' });
}

export function enqueueTrack(track: Track) {
  playerStore.addToQueue(track);
  featuresStore.showToast({ title: 'Added to queue', subtitle: track.title, severity: 'info' });
}

/** A real Fisher-Yates shuffle; the old sort(random) pattern biases large lists. */
export function shuffledCopy<T>(items: readonly T[]): T[] {
  const copy = [...items];
  for (let index = copy.length - 1; index > 0; index -= 1) {
    const swap = Math.floor(Math.random() * (index + 1));
    [copy[index], copy[swap]] = [copy[swap], copy[index]];
  }
  return copy;
}

export function enqueueTracks(tracks: Track[], label?: string) {
  if (tracks.length === 0) return;
  playerStore.addToQueueAll(tracks);
  featuresStore.showToast({
    title: `Added ${tracks.length} ${tracks.length === 1 ? 'track' : 'tracks'} to queue`,
    subtitle: label,
    severity: 'info',
  });
}

export function enqueueTracksShuffled(tracks: Track[], label?: string) {
  if (tracks.length === 0) return;
  if (tracks.length === 1) {
    enqueueTracks(tracks, label);
    return;
  }
  playerStore.addToQueueAll(shuffledCopy(tracks));
  featuresStore.showToast({
    title: `Added ${tracks.length} tracks to queue (shuffled)`,
    subtitle: label,
    severity: 'info',
  });
}

export function toggleTrackLike(track: Track) {
  const wasLiked = libraryStore.isLiked(track.id, track);
  libraryStore.toggleLike(track.id, track);
  featuresStore.showToast({
    title: wasLiked ? 'Removed from Liked Songs' : 'Added to Liked Songs',
    subtitle: track.title,
    severity: wasLiked ? 'info' : 'success',
  });
}

export function downloadTrack(track: Track) {
  libraryStore.enqueueDownload(track);
  featuresStore.showToast({
    title: 'Saved for offline playback',
    subtitle: track.codec ? `${track.title} · ${track.codec}` : track.title,
    severity: 'success',
  });
}
