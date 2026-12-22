/*
 * Copyright (C) 2023 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.lineage

import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.qs.tiles.AmbientDisplayTile
import com.android.systemui.qs.tiles.AODTile
import com.android.systemui.qs.tiles.PerformanceTile;
import com.android.systemui.qs.tiles.FanTile;
import com.android.systemui.qs.tiles.ABXYTile;
import com.android.systemui.qs.tiles.AnalogAxisTile;
import com.android.systemui.qs.tiles.AnalogSensitivityTile;
import com.android.systemui.qs.tiles.RightAnalogAxisTile;
import com.android.systemui.qs.tiles.DpadAnalogToggleTile;
import com.android.systemui.qs.tiles.GammaRGBTile;
import com.android.systemui.qs.tiles.DCDimmingEmuTile;
import com.android.systemui.qs.tiles.AnalogCalibrationTile;
import com.android.systemui.qs.tiles.DeepSleepModeTile;
import com.android.systemui.qs.tiles.MappingEditorTile;
import com.android.systemui.qs.tiles.ScreenMapTile;
import com.android.systemui.qs.tiles.RetroArchMenuButtonOverrideTile;
import com.android.systemui.qs.tiles.USBControllerSwitchTile;
import com.android.systemui.qs.tiles.ImmersiveModeTile;
import com.android.systemui.qs.tiles.GammaShaderTile;
import com.android.systemui.qs.tiles.DualStackTile;
import com.android.systemui.qs.tiles.LaunchGuardTile;
import com.android.systemui.qs.tiles.SecondaryDisplayAppsTile;
import com.android.systemui.qs.tiles.GammaDualFocusTile;
import com.android.systemui.qs.tiles.GammaSecondaryDisplayTile;
import com.android.systemui.qs.tiles.GammaSplitBrightnessTile;
import com.android.systemui.qs.tiles.GlobalBFITile;
import com.android.systemui.qs.tiles.LcdOverdriveTile;
import com.android.systemui.qs.tiles.RG477VTile;
import com.android.systemui.qs.tiles.GammaEQTile;
import com.android.systemui.qs.tiles.GammaRefreshTile;
import com.android.systemui.qs.tiles.ExternalResizeTile;
import com.android.systemui.qs.tiles.ExternalDockingTile;
import com.android.systemui.qs.tiles.ExternalMirrorTile;
import com.android.systemui.qs.tiles.CaffeineTile
import com.android.systemui.qs.tiles.CellularTile
import com.android.systemui.qs.tiles.HeadsUpTile
import com.android.systemui.qs.tiles.PowerShareTile
import com.android.systemui.qs.tiles.ProfilesTile
import com.android.systemui.qs.tiles.ReadingModeTile
import com.android.systemui.qs.tiles.SyncTile
import com.android.systemui.qs.tiles.UsbTetherTile
import com.android.systemui.qs.tiles.VpnTile
import com.android.systemui.qs.tiles.WifiTile

import dagger.Binds
import dagger.Module
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey

@Module
interface LineageModule {
    /** Inject AmbientDisplayTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(AmbientDisplayTile.TILE_SPEC)
    fun bindAmbientDisplayTile(ambientDisplayTile: AmbientDisplayTile): QSTileImpl<*>

    /** Inject AODTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(AODTile.TILE_SPEC)
    fun bindAODTile(aodTile: AODTile): QSTileImpl<*>

    /** Inject PerformanceTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(PerformanceTile.TILE_SPEC)
    fun bindPerformanceTile(performanceTile: PerformanceTile): QSTileImpl<*>
	
    /** Inject FanTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(FanTile.TILE_SPEC)
    fun bindFanTile(fanTile: FanTile): QSTileImpl<*>

    /** Inject ABXYTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(ABXYTile.TILE_SPEC)
    fun bindABXYTile(abxyTile: ABXYTile): QSTileImpl<*>

    /** Inject AnalogAxisTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(AnalogAxisTile.TILE_SPEC)
    fun bindAnalogAxisTile(analogaxisTile: AnalogAxisTile): QSTileImpl<*>

    /** Inject AnalogSensitivityTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(AnalogSensitivityTile.TILE_SPEC)
    fun bindAnalogSensitivityTile(analogsensitivityTile: AnalogSensitivityTile): QSTileImpl<*>

    /** Inject RightAnalogAxisTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(RightAnalogAxisTile.TILE_SPEC)
    fun bindRightAnalogAxisTile(rightanalogaxisTile: RightAnalogAxisTile): QSTileImpl<*>

    /** Inject DpadAnalogToggleTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(DpadAnalogToggleTile.TILE_SPEC)
    fun bindDpadAnalogToggleTile(dpadAnalogToggleTile: DpadAnalogToggleTile): QSTileImpl<*>

    /** Inject GammaRGBTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(GammaRGBTile.TILE_SPEC)
    fun bindGammaRGBTile(gammaRGBTile: GammaRGBTile): QSTileImpl<*>

    /** Inject DCDimmingEmuTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(DCDimmingEmuTile.TILE_SPEC)
    fun bindDCDimmingEmuTile(dcDimmingEmuTile: DCDimmingEmuTile): QSTileImpl<*>

    /** Inject AnalogCalibrationTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(AnalogCalibrationTile.TILE_SPEC)
    fun bindAnalogCalibrationTile(analogCalibrationTile: AnalogCalibrationTile): QSTileImpl<*>

    /** Inject DeepSleepModeTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(DeepSleepModeTile.TILE_SPEC)
    fun bindDeepSleepModeTile(deepSleepModeTile: DeepSleepModeTile): QSTileImpl<*>

    /** Inject RetroArchMenuButtonOverrideTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(RetroArchMenuButtonOverrideTile.TILE_SPEC)
    fun bindRetroArchMenuButtonOverrideTile(retroArchMenuButtonOverrideTile: RetroArchMenuButtonOverrideTile): QSTileImpl<*>

    /** Inject USBControllerSwitchTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(USBControllerSwitchTile.TILE_SPEC)
    fun bindUSBControllerSwitchTile(usbControllerSwitchTile: USBControllerSwitchTile): QSTileImpl<*>

    /** Inject ImmersiveModeTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(ImmersiveModeTile.TILE_SPEC)
    fun bindImmersiveModeTile(immersiveModeTile: ImmersiveModeTile): QSTileImpl<*>

    /** Inject GammaShaderTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(GammaShaderTile.TILE_SPEC)
    fun bindGammaShaderTile(gammaShaderTile: GammaShaderTile): QSTileImpl<*>

    /** Inject GammaDualFocusTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(GammaDualFocusTile.TILE_SPEC)
    fun bindGammaDualFocusTile(gammadualFocusTile: GammaDualFocusTile): QSTileImpl<*>

    /** Inject GammaSecondaryDisplayTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(GammaSecondaryDisplayTile.TILE_SPEC)
    fun bindGammaSecondaryDisplayTile(gammaSecondaryDisplayTile: GammaSecondaryDisplayTile): QSTileImpl<*>

    /** Inject GammaSplitBrightnessTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(GammaSplitBrightnessTile.TILE_SPEC)
    fun bindGammaSplitBrightnessTile(gammaSplitBrightnessTile: GammaSplitBrightnessTile): QSTileImpl<*>


    /** Inject LcdOverdriveTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(LcdOverdriveTile.TILE_SPEC)
    fun bindLcdOverdriveTile(lcdOverdriveTile: LcdOverdriveTile): QSTileImpl<*>

    /** Inject GlobalBFITile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(GlobalBFITile.TILE_SPEC)
    fun bindGlobalBFITile(globalBFITile: GlobalBFITile): QSTileImpl<*>

    /** Inject 477V into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(RG477VTile.TILE_SPEC)
    fun bindRG477VTile(RG477vTile: RG477VTile): QSTileImpl<*>

    /** Inject GammaRefreshTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(GammaRefreshTile.TILE_SPEC)
    fun bindGammaRefreshTile(gammaRefreshTile: GammaRefreshTile): QSTileImpl<*>

    /** Inject ExternalResizeTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(ExternalResizeTile.TILE_SPEC)
    fun bindExternalResizeTile(externalResizeTile: ExternalResizeTile): QSTileImpl<*>

    /** Inject ExternalDockingTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(ExternalDockingTile.TILE_SPEC)
    fun bindExternalDockingTile(externalDockingTile: ExternalDockingTile): QSTileImpl<*>

    /** Inject ExternalMirrorTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(ExternalMirrorTile.TILE_SPEC)
    fun bindExternalMirrorTile(externalMirrorTile: ExternalMirrorTile): QSTileImpl<*>

    /** Inject GammaDualStackTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(DualStackTile.TILE_SPEC)
    fun bindDualStackTile(dualStackTile: DualStackTile): QSTileImpl<*>

    /** Inject LaunchGuardTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(LaunchGuardTile.TILE_SPEC)
    fun bindLaunchGuardTile(launchGuardTile: LaunchGuardTile): QSTileImpl<*>

    /** Inject SecondaryDisplayAppsTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(SecondaryDisplayAppsTile.TILE_SPEC)
    fun bindSecondaryDisplayAppsTile(secondaryDisplayAppsTile: SecondaryDisplayAppsTile): QSTileImpl<*>
    
    /** Inject GammaEQTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(GammaEQTile.TILE_SPEC)
    fun bindGammaEQTile(gammaEQTile: GammaEQTile): QSTileImpl<*>

    /** Inject MappingEditorTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(MappingEditorTile.TILE_SPEC)
    fun bindMappingEditorTile(mappingEditorTile: MappingEditorTile): QSTileImpl<*>

    /** Inject ScreenMapTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(ScreenMapTile.TILE_SPEC)
    fun bindScreenMapTile(screenMapTile: ScreenMapTile): QSTileImpl<*>

    /** Inject CaffeineTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(CaffeineTile.TILE_SPEC)
    fun bindCaffeineTile(caffeineTile: CaffeineTile): QSTileImpl<*>

    /** Inject CellularTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(CellularTile.TILE_SPEC)
    fun bindCellularTile(cellularTile: CellularTile): QSTileImpl<*>

    /** Inject HeadsUpTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(HeadsUpTile.TILE_SPEC)
    fun bindHeadsUpTile(headsUpTile: HeadsUpTile): QSTileImpl<*>

    /** Inject PowerShareTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(PowerShareTile.TILE_SPEC)
    fun bindPowerShareTile(powerShareTile: PowerShareTile): QSTileImpl<*>

    /** Inject ProfilesTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(ProfilesTile.TILE_SPEC)
    fun bindProfilesTile(profilesTile: ProfilesTile): QSTileImpl<*>

    /** Inject ReadingModeTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(ReadingModeTile.TILE_SPEC)
    fun bindReadingModeTile(readingModeTile: ReadingModeTile): QSTileImpl<*>

    /** Inject SyncTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(SyncTile.TILE_SPEC)
    fun bindSyncTile(syncTile: SyncTile): QSTileImpl<*>

    /** Inject UsbTetherTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(UsbTetherTile.TILE_SPEC)
    fun bindUsbTetherTile(usbTetherTile: UsbTetherTile): QSTileImpl<*>

    /** Inject VpnTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(VpnTile.TILE_SPEC)
    fun bindVpnTile(vpnTile: VpnTile): QSTileImpl<*>

    /** Inject WifiTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(WifiTile.TILE_SPEC)
    fun bindWifiTile(wifiTile: WifiTile): QSTileImpl<*>
}
