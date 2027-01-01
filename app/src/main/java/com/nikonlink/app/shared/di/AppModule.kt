package com.nikonlink.app.shared.di

import android.content.Context
import androidx.room.Room
import com.nikonlink.app.device.ble.BleManager
import com.nikonlink.app.device.connect.ConnectionManager
import com.nikonlink.app.device.connect.ConnectionStateMachine
import com.nikonlink.app.device.ptp.PtpSessionManager
import com.nikonlink.app.device.ptp.PtpIdentityStore
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.device.wifi_ap.WifiManager
import com.nikonlink.app.device.wifi_sta.LocalNetworkInterfaceResolver
import com.nikonlink.app.device.wifi_sta.StaNetworkRequester
import com.nikonlink.app.device.wifi_sta.WifiDirectConnector
import com.nikonlink.app.device.wifi_sta.WifiScanner
import com.nikonlink.app.shared.data.NLinkDatabase
import com.nikonlink.app.shared.data.PairedDeviceDao
import com.nikonlink.app.shared.data.TransferHistoryDao
import com.nikonlink.app.device.data.DeviceRepository
import com.nikonlink.app.camera.data.TransferRepository
import com.nikonlink.app.camera.gallery.ThumbnailCache
import com.nikonlink.app.camera.liveview.LiveViewManager
import com.nikonlink.app.capture.RemoteShootingManager
import com.nikonlink.app.camera.params.CameraParameterManager
import com.nikonlink.app.camera.params.DigeekerShutterCountClient
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.shared.common.AppEventLogger
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.update.UpdateChecker
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Hilt 依赖注入模块
 * PRD 4.2: DI 框架 - Hilt（官方推荐，编译期验证）
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideBleManager(
        @ApplicationContext context: Context
    ): BleManager = BleManager(context)

    @Provides
    @Singleton
    fun provideWifiManager(
        @ApplicationContext context: Context,
        connFlags: com.nikonlink.app.device.connect.ConnFlags,
        settings: com.nikonlink.app.shared.common.AppSettings
    ): WifiManager = WifiManager(context, connFlags, settings)

    @Provides
    @Singleton
    fun provideWifiScanner(
        @ApplicationContext context: Context,
        localInterfaces: LocalNetworkInterfaceResolver,
        connFlags: com.nikonlink.app.device.connect.ConnFlags,
        routes: com.nikonlink.app.device.wifi_sta.StaSocketRouteResolver
    ): WifiScanner = WifiScanner(context, localInterfaces, connFlags, routes)

    @Provides
    @Singleton
    fun providePtpSessionManager(
        identityStore: PtpIdentityStore,
        eventLogger: AppEventLogger,
        connFlags: com.nikonlink.app.device.connect.ConnFlags,
        funnel: com.nikonlink.app.device.connect.ConnFunnel
    ): PtpSessionManager = PtpSessionManager(identityStore, eventLogger, connFlags, funnel)

    @Provides
    @Singleton
    fun provideConnectionStateMachine(): ConnectionStateMachine = ConnectionStateMachine()

    @Provides
    @Singleton
    fun provideConnectionManager(
        @ApplicationContext context: Context,
        bleManager: BleManager,
        wifiManager: WifiManager,
        wifiScanner: WifiScanner,
        ptpSessionManager: PtpSessionManager,
        usbPtpManager: UsbPtpManager,
        stateMachine: ConnectionStateMachine,
        deviceRepository: DeviceRepository,
        transferManager: TransferManager,
        connector: WifiDirectConnector,
        eventLogger: AppEventLogger,
        apGatewayResolver: com.nikonlink.app.device.wifi_ap.ApGatewayResolver,
        connFlags: com.nikonlink.app.device.connect.ConnFlags,
        funnel: com.nikonlink.app.device.connect.ConnFunnel,
        preflight: com.nikonlink.app.device.connect.PreflightGate,
        staHostRegistrar: com.nikonlink.app.device.wifi_sta.StaHostRegistrar,
        wifiDropWatcher: com.nikonlink.app.device.wifi_sta.WifiDropReasonWatcher,
        apConnection: com.nikonlink.app.device.ap.ApConnectionService,
        staRoutes: com.nikonlink.app.device.wifi_sta.StaSocketRouteResolver
    ): ConnectionManager = ConnectionManager(
        context,
        bleManager,
        wifiManager,
        wifiScanner,
        ptpSessionManager,
        usbPtpManager,
        stateMachine,
        deviceRepository,
        transferManager,
        connector,
        eventLogger,
        apGatewayResolver,
        connFlags,
        funnel,
        preflight,
        staHostRegistrar,
        wifiDropWatcher,
        apConnection,
        staRoutes
    )

    @Provides
    @Singleton
    fun provideRemoteShootingManager(
        ptpSessionManager: PtpSessionManager,
        usbPtpManager: UsbPtpManager,
        apConnection: com.nikonlink.app.device.ap.ApConnectionService,
        liveViewManager: LiveViewManager,
        settings: AppSettings
    ): RemoteShootingManager =
        RemoteShootingManager(ptpSessionManager, usbPtpManager, apConnection, liveViewManager, settings)

    @Provides
    @Singleton
    fun provideCameraParameterManager(
        @ApplicationContext context: Context,
        ptpSessionManager: PtpSessionManager,
        usbPtpManager: UsbPtpManager,
        apConnection: com.nikonlink.app.device.ap.ApConnectionService,
        transferManager: TransferManager,
        digeekerShutterCountClient: DigeekerShutterCountClient,
        settings: AppSettings,
        liveViewManager: LiveViewManager
    ): CameraParameterManager = CameraParameterManager(
        context,
        ptpSessionManager,
        usbPtpManager,
        apConnection,
        transferManager,
        digeekerShutterCountClient,
        settings
    ).apply {
        // FR-71（ADR-001 方案 B）：把「监看是否在跑」注入参数管理器。
        // 用 lambda 而不是直接持有 LiveViewManager，避免两个单例互相注入成环
        // （LiveViewManager 也依赖参数相关能力）；且这里只读一个 StateFlow 的当前值。
        liveViewActive = {
            liveViewManager.liveViewState.value ==
                com.nikonlink.app.camera.liveview.LiveViewState.RUNNING
        }
    }

    @Provides
    @Singleton
    fun provideTransferManager(
        @ApplicationContext context: Context,
        ptpSessionManager: PtpSessionManager,
        usbPtpManager: UsbPtpManager,
        apConnection: com.nikonlink.app.device.ap.ApConnectionService,
        transferRepository: TransferRepository,
        thumbnailCache: ThumbnailCache,
        wifiManager: WifiManager,
        settings: AppSettings,
        eventLogger: AppEventLogger,
        connFlags: com.nikonlink.app.device.connect.ConnFlags,
        baselineMetrics: com.nikonlink.app.shared.metrics.BaselineMetrics
    ): TransferManager = TransferManager(
        context,
        ptpSessionManager,
        usbPtpManager,
        apConnection,
        transferRepository,
        thumbnailCache,
        wifiManager,
        settings,
        eventLogger,
        connFlags,
        baselineMetrics
    )

    @Provides
    @Singleton
    fun provideLiveViewManager(
        ptpSessionManager: PtpSessionManager,
        usbPtpManager: UsbPtpManager,
        apConnection: com.nikonlink.app.device.ap.ApConnectionService,
        apLinkLocks: com.nikonlink.app.device.ap.ApLinkLocks,
        connFlags: com.nikonlink.app.device.connect.ConnFlags,
        eventLogger: AppEventLogger,
        baselineMetrics: com.nikonlink.app.shared.metrics.BaselineMetrics,
        transferManager: com.nikonlink.app.camera.gallery.TransferManager,
        @ApplicationContext context: Context
    ): LiveViewManager =
        LiveViewManager(
            ptpSessionManager, usbPtpManager, apConnection, apLinkLocks, connFlags,
            eventLogger, baselineMetrics, transferManager, context
        )

    @Provides
    @Singleton
    fun provideDatabase(
        @ApplicationContext context: Context
    ): NLinkDatabase = Room.databaseBuilder(
        context,
        NLinkDatabase::class.java,
        "n-link.db"
    ).addMigrations(
        NLinkDatabase.MIGRATION_1_2, NLinkDatabase.MIGRATION_2_3, NLinkDatabase.MIGRATION_3_4
    ).build()

    @Provides
    @Singleton
    fun provideTransferHistoryDao(db: NLinkDatabase): TransferHistoryDao = db.transferHistoryDao()

    @Provides
    @Singleton
    fun providePairedDeviceDao(db: NLinkDatabase): PairedDeviceDao = db.pairedDeviceDao()

    @Provides
    @Singleton
    fun providePhotoMarkDao(db: NLinkDatabase): com.nikonlink.app.shared.data.PhotoMarkDao =
        db.photoMarkDao()

    @Provides
    @Singleton
    fun provideUsbPtpManager(
        @ApplicationContext context: Context,
        eventLogger: AppEventLogger,
        connFlags: com.nikonlink.app.device.connect.ConnFlags,
        apConnection: com.nikonlink.app.device.ap.ApConnectionService
    ): UsbPtpManager = UsbPtpManager(context, eventLogger, connFlags, apConnection)

    @Provides
    @Singleton
    fun provideUpdateChecker(
        @ApplicationContext context: Context,
        eventLogger: AppEventLogger
    ): UpdateChecker = UpdateChecker(context, eventLogger)
}
