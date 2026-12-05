import React, {useEffect, useMemo, useState} from 'react';
import {StyleSheet, Switch, Text, View} from 'react-native';
import Slider from '@react-native-community/slider';
import {
  getFarRequestThresholdKm,
  getNearRequestThresholdKm,
  getSnipeModeEnabled,
  setFarRequestThresholdKm,
  setNearRequestThresholdKm,
  setSnipeModeEnabled,
} from '../lib/requestAlertSettings';
import {
  mirrorFarRequestThresholdKm,
  mirrorNearRequestThresholdKm,
  mirrorSnipeModeEnabled,
} from '../native/FareOverlay';
import {ThemeColors, useThemeColors} from '../theme/colors';

const MIN_FAR_KM = 1;
const MAX_FAR_KM = 15;
const MIN_NEAR_KM = 0.1;
const MAX_NEAR_KM = 3;

export default function RequestAlertThresholdsSection() {
  const [farKm, setFarKm] = useState(5);
  const [nearKm, setNearKm] = useState(1);
  const [snipeMode, setSnipeMode] = useState(false);
  const colors = useThemeColors();
  const styles = useMemo(() => createStyles(colors), [colors]);

  useEffect(() => {
    getFarRequestThresholdKm().then(value => {
      setFarKm(value);
      mirrorFarRequestThresholdKm(value);
    });
    getNearRequestThresholdKm().then(value => {
      setNearKm(value);
      mirrorNearRequestThresholdKm(value);
    });
    getSnipeModeEnabled().then(value => {
      setSnipeMode(value);
      mirrorSnipeModeEnabled(value);
    });
    // Runs once on mount, same pattern as OverlaySizeSection's setup effect.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const handleFarCommit = async (value: number) => {
    await setFarRequestThresholdKm(value);
    mirrorFarRequestThresholdKm(value);
  };

  const handleNearCommit = async (value: number) => {
    await setNearRequestThresholdKm(value);
    mirrorNearRequestThresholdKm(value);
  };

  const handleSnipeModeChange = async (value: boolean) => {
    setSnipeMode(value);
    await setSnipeModeEnabled(value);
    mirrorSnipeModeEnabled(value);
  };

  return (
    <View style={styles.section}>
      <Text style={styles.heading}>Request Alert Distances</Text>

      <Text style={styles.label}>Red (skip it) beyond: {farKm.toFixed(1)} km</Text>
      <Slider
        style={styles.slider}
        minimumValue={MIN_FAR_KM}
        maximumValue={MAX_FAR_KM}
        step={0.5}
        value={farKm}
        onValueChange={setFarKm}
        onSlidingComplete={handleFarCommit}
        minimumTrackTintColor={colors.danger}
      />

      <Text style={styles.label}>Green (grab it) under: {nearKm.toFixed(1)} km</Text>
      <Slider
        style={styles.slider}
        minimumValue={MIN_NEAR_KM}
        maximumValue={MAX_NEAR_KM}
        step={0.1}
        value={nearKm}
        onValueChange={setNearKm}
        onSlidingComplete={handleNearCommit}
        minimumTrackTintColor={colors.success}
      />

      <View style={styles.toggleRow}>
        <View style={styles.toggleTextBlock}>
          <Text style={styles.toggleLabel}>Snipe Mode</Text>
          <Text style={styles.toggleSublabel}>
            Auto-accept under {nearKm.toFixed(1)} km and auto-reject beyond {farKm.toFixed(1)} km
          </Text>
        </View>
        <Switch
          value={snipeMode}
          onValueChange={handleSnipeModeChange}
          trackColor={{false: colors.border, true: colors.success}}
        />
      </View>
    </View>
  );
}

const createStyles = (colors: ThemeColors) =>
  StyleSheet.create({
    section: {
      marginBottom: 16,
    },
    heading: {
      fontSize: 13,
      fontWeight: '600',
      color: colors.textSecondary,
      marginBottom: 6,
    },
    label: {
      fontSize: 13,
      color: colors.textSecondary,
      marginBottom: 6,
    },
    slider: {
      width: '100%',
      height: 40,
    },
    toggleRow: {
      flexDirection: 'row',
      alignItems: 'center',
      justifyContent: 'space-between',
      marginTop: 10,
      paddingTop: 10,
      borderTopWidth: StyleSheet.hairlineWidth,
      borderTopColor: colors.border,
    },
    toggleTextBlock: {
      flex: 1,
      paddingRight: 12,
    },
    toggleLabel: {
      fontSize: 14,
      fontWeight: '600',
      color: colors.textPrimary,
    },
    toggleSublabel: {
      fontSize: 12,
      color: colors.textSecondary,
      marginTop: 2,
    },
  });