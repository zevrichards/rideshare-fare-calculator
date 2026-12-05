import {NativeEventEmitter, NativeModules, Platform} from 'react-native';
import {RateCard} from '../lib/rateCards';

interface FareOverlayNativeModule {
  appVersion?: string;
  hasOverlayPermission(): Promise<boolean>;
  requestOverlayPermission(): void;
  hasLocationPermission(): Promise<boolean>;
  hasAccessibilityServiceEnabled(): Promise<boolean>;
  requestAccessibilityServiceEnable(): void;
  setAllAppsOnline(online: boolean): Promise<boolean>;
  getDiagnosticLog(): Promise<string>;
  clearDiagnosticLog(): void;
  copyToClipboard(text: string): void;
  getDailyEarnings(): Promise<DailyEarnings>;
  startTrip(destLat: number | null, destLng: number | null): Promise<boolean>;
  stopTrip(): void;
  getActiveTrip(): Promise<TripSnapshot | null>;
  getPreferredNavApp(): Promise<string>;
  setPreferredNavApp(packageName: string): void;
  openDefaultAppSettings(): void;
  setSelectedRateCard(id: string): void;
  setRateCard(cardJson: string): void;
  setSurgeMultiplier(value: number): void;
  setOverlayScale(value: number): void;
  setUseWazeEstimate(value: boolean): void;
  setFarRequestThresholdKm(value: number): void;
  setNearRequestThresholdKm(value: number): void;
  setSnipeModeEnabled(enabled: boolean): void;
  addListener(eventName: string): void;
  removeListeners(count: number): void;
}

export interface TripCompletedEvent {
  distanceKm: number;
  minutes: number;
  total: number;
}

// Mirrors FareTrackingService.kt's TripSnapshot. estimatedDistanceKm/
// estimatedMinutes are the inputs native used for the pre-trip estimate
// (both null together if no destination was parsed from the intercept) --
// shipped as raw components, not a pre-computed total, so JS can run the
// same calculateFareBreakdown it already uses elsewhere and get a real
// Base/Distance/Time breakdown instead of just a dollar figure.
export interface TripSnapshot {
  distanceKm: number;
  elapsedMinutes: number;
  rateCardId: string;
  surgeMultiplier: number;
  estimatedDistanceKm: number | null;
  estimatedMinutes: number | null;
}

// Passively captured whenever the driver happens to open each app's own
// Earnings screen -- null means no figure has been seen for today yet.
export interface DailyEarnings {
  ttrs: number | null;
  allridi: number | null;
}

export const NAV_APPS = {
  WAZE: 'com.waze',
  GOOGLE_MAPS: 'com.google.android.apps.maps',
} as const;

export type NavAppPackage = (typeof NAV_APPS)[keyof typeof NAV_APPS];

export const isOverlaySupported = Platform.OS === 'android';

const nativeModule: FareOverlayNativeModule | null = isOverlaySupported
  ? NativeModules.FareOverlay
  : null;

export const APP_VERSION: string | null = nativeModule?.appVersion ?? null;

const emitter = nativeModule ? new NativeEventEmitter(NativeModules.FareOverlay) : null;

export async function hasOverlayPermission(): Promise<boolean> {
  if (!nativeModule) {
    return false;
  }
  return nativeModule.hasOverlayPermission();
}

export function requestOverlayPermission(): void {
  nativeModule?.requestOverlayPermission();
}

// Auto-detects "Start Ride" in TTRS/Allridi via an opt-in Accessibility
// Service (see RideTriggerAccessibilityService.kt) -- entirely optional,
// every other trip-start path keeps working regardless of this. Unlike
// other permissions, the OS only ever grants this via its own Settings
// screen, never a runtime dialog.
export async function hasAccessibilityServiceEnabled(): Promise<boolean> {
  if (!nativeModule) {
    return false;
  }
  return nativeModule.hasAccessibilityServiceEnabled();
}

// Flips both driver apps online/offline in turn. false means the accessibility
// service wasn't running, so nothing happened.
export async function setAllAppsOnline(online: boolean): Promise<boolean> {
  if (!nativeModule) {
    return false;
  }
  return nativeModule.setAllAppsOnline(online);
}

export function requestAccessibilityServiceEnable(): void {
  nativeModule?.requestAccessibilityServiceEnable();
}

// Reads RideTriggerAccessibilityService's on-device diagnostic log --
// readable straight from the app UI, since the service normally fires while
// the driver is out on the road with no computer/adb around to see logcat.
export async function getDiagnosticLog(): Promise<string> {
  if (!nativeModule) {
    return '';
  }
  return nativeModule.getDiagnosticLog();
}

export function clearDiagnosticLog(): void {
  nativeModule?.clearDiagnosticLog();
}

export function copyToClipboard(text: string): void {
  nativeModule?.copyToClipboard(text);
}

export async function getDailyEarnings(): Promise<DailyEarnings> {
  if (!nativeModule) {
    return {ttrs: null, allridi: null};
  }
  return nativeModule.getDailyEarnings();
}

export async function startOverlayTrip(
  destLat: number | null,
  destLng: number | null,
): Promise<boolean> {
  if (!nativeModule) {
    return false;
  }
  return nativeModule.startTrip(destLat, destLng);
}

export function stopOverlayTrip(): void {
  nativeModule?.stopTrip();
}

// One-time read of a trip already in progress, e.g. TripScreen mounting
// after the overlay was tapped for a trip started via nav-intercept. Returns
// null if no trip is currently running.
export async function getActiveTrip(): Promise<TripSnapshot | null> {
  if (!nativeModule) {
    return null;
  }
  return nativeModule.getActiveTrip();
}

export async function getPreferredNavApp(): Promise<NavAppPackage> {
  if (!nativeModule) {
    return NAV_APPS.WAZE;
  }
  return (await nativeModule.getPreferredNavApp()) as NavAppPackage;
}

export function setPreferredNavApp(packageName: NavAppPackage): void {
  nativeModule?.setPreferredNavApp(packageName);
}

export function openDefaultAppSettings(): void {
  nativeModule?.openDefaultAppSettings();
}

// These mirror JS's AsyncStorage-backed rate card state (src/lib/rateCards.ts,
// the source of truth for the app's own UI) into native SharedPreferences,
// so an intercepted trip -- which never touches JS -- still uses the
// currently-selected card/surge. One-way write-through, not a live sync.
export function mirrorSelectedRateCard(id: string): void {
  nativeModule?.setSelectedRateCard(id);
}

export function mirrorRateCard(card: RateCard): void {
  nativeModule?.setRateCard(JSON.stringify(card));
}

export function mirrorSurgeMultiplier(value: number): void {
  nativeModule?.setSurgeMultiplier(value);
}

export function mirrorOverlayScale(value: number): void {
  nativeModule?.setOverlayScale(value);
}

export function mirrorUseWazeEstimate(value: boolean): void {
  nativeModule?.setUseWazeEstimate(value);
}

export function mirrorFarRequestThresholdKm(value: number): void {
  nativeModule?.setFarRequestThresholdKm(value);
}

export function mirrorNearRequestThresholdKm(value: number): void {
  nativeModule?.setNearRequestThresholdKm(value);
}

export function mirrorSnipeModeEnabled(enabled: boolean): void {
  nativeModule?.setSnipeModeEnabled(enabled);
}

export function subscribeToTripCompleted(
  listener: (event: TripCompletedEvent) => void,
): () => void {
  if (!emitter) {
    return () => {};
  }
  const subscription = emitter.addListener('onTripCompleted', listener);
  return () => subscription.remove();
}

// Fires roughly once a second while a trip is running, whether it was
// started via startOverlayTrip() or by a nav-intercept.
export function subscribeToTripTick(
  listener: (snapshot: TripSnapshot) => void,
): () => void {
  if (!emitter) {
    return () => {};
  }
  const subscription = emitter.addListener('onTripTick', listener);
  return () => subscription.remove();
}