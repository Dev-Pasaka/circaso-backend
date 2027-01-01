package com.circaso.ramp.di

import com.circaso.identity.api.RecoveryChecks
import com.circaso.infrastructure.api.Config
import com.circaso.infrastructure.api.DatabaseModuleSpec
import com.circaso.infrastructure.api.Databases
import com.circaso.infrastructure.api.OpsJob
import com.circaso.infrastructure.api.RedisScopes
import com.circaso.infrastructure.api.ScheduledJob
import com.circaso.infrastructure.api.Secrets
import com.circaso.infrastructure.api.StartupJob
import com.circaso.integrations.api.CollectionNotifications
import com.circaso.integrations.api.CustodySetups
import com.circaso.integrations.api.DEV_TREASURY
import com.circaso.integrations.api.EmailTemplateIds
import com.circaso.integrations.api.KycNotifications
import com.circaso.integrations.api.TreasuryCustody
import com.circaso.payments.api.CashOutOrderListener
import com.circaso.payments.api.CashOutPolicy
import com.circaso.payments.api.PartnerCashOut
import com.circaso.payments.api.PartnerKycListener
import com.circaso.payments.api.PartnerKycPolicy
import com.circaso.payments.api.PartnerKycScreen
import com.circaso.payments.api.PartnerTopUps
import com.circaso.payments.api.TopUpListener
import com.circaso.ramp.api.Ramp
import com.circaso.ramp.api.RampAdmin
import com.circaso.ramp.api.RampEngineAdmin
import com.circaso.ramp.api.RampFrames
import com.circaso.ramp.api.RampRatesAdmin
import com.circaso.ramp.api.RampSecurityAdmin
import com.circaso.ramp.data.cache.NodeTradingSessions
import com.circaso.ramp.data.cache.RampExpiry
import com.circaso.ramp.data.cache.RealtimeFramesImpl
import com.circaso.ramp.data.cache.RedisCeremonies
import com.circaso.ramp.data.cache.RedisCounters
import com.circaso.ramp.data.cache.RedisOnlineSessionCopies
import com.circaso.ramp.data.cache.RedisPinAttempts
import com.circaso.ramp.data.cache.RedisSignInCodes
import com.circaso.ramp.data.repositories.BlockRepositoryImpl
import com.circaso.ramp.data.repositories.CommissionRepositoryImpl
import com.circaso.ramp.data.repositories.CredentialRepositoryImpl
import com.circaso.ramp.data.repositories.DatabaseTransactor
import com.circaso.ramp.data.repositories.EngineSettingsRepositoryImpl
import com.circaso.ramp.data.repositories.InsightRepositoryImpl
import com.circaso.ramp.data.repositories.KesWithdrawalRepositoryImpl
import com.circaso.ramp.data.repositories.MerchantAlertRepositoryImpl
import com.circaso.ramp.data.repositories.MerchantRepositoryImpl
import com.circaso.ramp.data.repositories.MerchantSecurityRepositoryImpl
import com.circaso.ramp.data.repositories.MerchantWalletRepositoryImpl
import com.circaso.ramp.data.repositories.OrderEventRepositoryImpl
import com.circaso.ramp.data.repositories.OrderRepositoryImpl
import com.circaso.ramp.data.repositories.PasskeyRepositoryImpl
import com.circaso.ramp.data.repositories.PayoutHoldRepositoryImpl
import com.circaso.ramp.data.repositories.PayoutNumberRepositoryImpl
import com.circaso.ramp.data.repositories.PersonClearanceRepositoryImpl
import com.circaso.ramp.data.repositories.PreviewAccessRepositoryImpl
import com.circaso.ramp.data.repositories.PricingRepositoryImpl
import com.circaso.ramp.data.repositories.QuoteRepositoryImpl
import com.circaso.ramp.data.repositories.RampOutboxImpl
import com.circaso.ramp.data.repositories.RecoveryCheckRepositoryImpl
import com.circaso.ramp.data.repositories.ReservationRepositoryImpl
import com.circaso.ramp.data.repositories.RevenueWalletRepositoryImpl
import com.circaso.ramp.data.repositories.RoutingLogRepositoryImpl
import com.circaso.ramp.data.repositories.SecuritySettingsRepositoryImpl
import com.circaso.ramp.data.repositories.SessionRepositoryImpl
import com.circaso.ramp.data.repositories.SettingsRepositoryImpl
import com.circaso.ramp.data.repositories.SettlementRepositoryImpl
import com.circaso.ramp.data.repositories.StatementRepositoryImpl
import com.circaso.ramp.data.repositories.TestPayoutRepositoryImpl
import com.circaso.ramp.data.repositories.TopUpRepositoryImpl
import com.circaso.ramp.data.repositories.VerificationRepositoryImpl
import com.circaso.ramp.data.repositories.WithdrawalDestinationRepositoryImpl
import com.circaso.ramp.data.repositories.WithdrawalRepositoryImpl
import com.circaso.ramp.data.support.Eip55Addresses
import com.circaso.ramp.data.support.EnvelopeVault
import com.circaso.ramp.data.support.HmacIdentityKeys
import com.circaso.ramp.data.support.HmacLockLinks
import com.circaso.ramp.data.support.HttpPromptTransport
import com.circaso.ramp.data.support.LoggedAlerts
import com.circaso.ramp.data.support.LoggedPayoutJournal
import com.circaso.ramp.data.support.MasterKeyWebhookSecrets
import com.circaso.ramp.data.support.RatePricing
import com.circaso.ramp.data.support.SecureTokens
import com.circaso.ramp.data.support.SettingsUsdcContracts
import com.circaso.ramp.data.support.YubicoPasskeys
import com.circaso.ramp.data.tables.BlocksTable
import com.circaso.ramp.data.tables.CommissionsTable
import com.circaso.ramp.data.tables.EngineSettingsHistoryTable
import com.circaso.ramp.data.tables.EngineSettingsTable
import com.circaso.ramp.data.tables.FeeSettlementsTable
import com.circaso.ramp.data.tables.KesWithdrawalsTable
import com.circaso.ramp.data.tables.MerchantAlertsTable
import com.circaso.ramp.data.tables.MerchantCredentialsTable
import com.circaso.ramp.data.tables.MerchantPasskeysTable
import com.circaso.ramp.data.tables.MerchantSecurityTable
import com.circaso.ramp.data.tables.MerchantSessionsTable
import com.circaso.ramp.data.tables.MerchantWalletsTable
import com.circaso.ramp.data.tables.MerchantsTable
import com.circaso.ramp.data.tables.OrderEventsTable
import com.circaso.ramp.data.tables.OrdersTable
import com.circaso.ramp.data.tables.PayoutHoldsTable
import com.circaso.ramp.data.tables.PayoutNumbersTable
import com.circaso.ramp.data.tables.PreviewAccessTable
import com.circaso.ramp.data.tables.QuotesTable
import com.circaso.ramp.data.tables.RealtimeTable
import com.circaso.ramp.data.tables.RecoveryChecksTable
import com.circaso.ramp.data.tables.ReservationsTable
import com.circaso.ramp.data.tables.RevenueWalletsTable
import com.circaso.ramp.data.tables.RoutingDecisionsTable
import com.circaso.ramp.data.tables.SecuritySettingsTable
import com.circaso.ramp.data.tables.SettingsTable
import com.circaso.ramp.data.tables.TestPayoutsTable
import com.circaso.ramp.data.tables.TopUpsTable
import com.circaso.ramp.data.tables.VerificationsTable
import com.circaso.ramp.data.tables.WithdrawalDestinationsTable
import com.circaso.ramp.data.tables.WithdrawalsTable
import com.circaso.ramp.domain.models.SessionTally
import com.circaso.ramp.domain.ports.CeremonyStore
import com.circaso.ramp.domain.ports.CredentialVault
import com.circaso.ramp.domain.ports.EvmAddresses
import com.circaso.ramp.domain.ports.FrameSender
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.KesFloat
import com.circaso.ramp.domain.ports.KycGate
import com.circaso.ramp.domain.ports.LockLinks
import com.circaso.ramp.domain.ports.OnlineSessionCopies
import com.circaso.ramp.domain.ports.PasskeyCeremonies
import com.circaso.ramp.domain.ports.PayoutJournal
import com.circaso.ramp.domain.ports.PinAttempts
import com.circaso.ramp.domain.ports.Pricing
import com.circaso.ramp.domain.ports.PromptTransport
import com.circaso.ramp.domain.ports.RampAlerts
import com.circaso.ramp.domain.ports.RampCounters
import com.circaso.ramp.domain.ports.RampOutbox
import com.circaso.ramp.domain.ports.RampTokens
import com.circaso.ramp.domain.ports.RealtimeLog
import com.circaso.ramp.domain.ports.SignInCodes
import com.circaso.ramp.domain.ports.TradingSessions
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.ports.UsdcContracts
import com.circaso.ramp.domain.ports.WebhookSecretVault
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.CommissionRepository
import com.circaso.ramp.domain.repositories.CredentialRepository
import com.circaso.ramp.domain.repositories.EngineSettingsRepository
import com.circaso.ramp.domain.repositories.InsightRepository
import com.circaso.ramp.domain.repositories.KesWithdrawalRepository
import com.circaso.ramp.domain.repositories.MerchantAlertRepository
import com.circaso.ramp.domain.repositories.MerchantRepository
import com.circaso.ramp.domain.repositories.MerchantSecurityRepository
import com.circaso.ramp.domain.repositories.MerchantWalletRepository
import com.circaso.ramp.domain.repositories.OrderEventRepository
import com.circaso.ramp.domain.repositories.OrderRepository
import com.circaso.ramp.domain.repositories.PasskeyRepository
import com.circaso.ramp.domain.repositories.PayoutHoldRepository
import com.circaso.ramp.domain.repositories.PayoutNumberRepository
import com.circaso.ramp.domain.repositories.PersonClearanceRepository
import com.circaso.ramp.domain.repositories.PreviewAccessRepository
import com.circaso.ramp.domain.repositories.PricingSettingsRepository
import com.circaso.ramp.domain.repositories.QuoteRepository
import com.circaso.ramp.domain.repositories.RecoveryCheckRepository
import com.circaso.ramp.domain.repositories.ReservationRepository
import com.circaso.ramp.domain.repositories.RevenueWalletRepository
import com.circaso.ramp.domain.repositories.RoutingLogRepository
import com.circaso.ramp.domain.repositories.SecuritySettingsRepository
import com.circaso.ramp.domain.repositories.SessionRepository
import com.circaso.ramp.domain.repositories.SettingsRepository
import com.circaso.ramp.domain.repositories.SettlementRepository
import com.circaso.ramp.domain.repositories.StatementRepository
import com.circaso.ramp.domain.repositories.TestPayoutRepository
import com.circaso.ramp.domain.repositories.TopUpRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.ramp.domain.repositories.WithdrawalDestinationRepository
import com.circaso.ramp.domain.repositories.WithdrawalRepository
import com.circaso.ramp.domain.support.AlertSender
import com.circaso.ramp.domain.support.CollectionFees
import com.circaso.ramp.domain.support.DailySummaries
import com.circaso.ramp.domain.support.Engine
import com.circaso.ramp.domain.support.EngineBook
import com.circaso.ramp.domain.support.EngineFacts
import com.circaso.ramp.domain.support.FeeSweeps
import com.circaso.ramp.domain.support.FloatWallets
import com.circaso.ramp.domain.support.FloatWithdrawals
import com.circaso.ramp.domain.support.Gates
import com.circaso.ramp.domain.support.HeldIdentities
import com.circaso.ramp.domain.support.KesWithdrawals
import com.circaso.ramp.domain.support.MerchantAlerts
import com.circaso.ramp.domain.support.MerchantInsights
import com.circaso.ramp.domain.support.MerchantPasskeys
import com.circaso.ramp.domain.support.MerchantStatsBook
import com.circaso.ramp.domain.support.MerchantTopUps
import com.circaso.ramp.domain.support.MerchantViews
import com.circaso.ramp.domain.support.OrderFlow
import com.circaso.ramp.domain.support.PartnerKycStandings
import com.circaso.ramp.domain.support.PartnerRoute
import com.circaso.ramp.domain.support.PayoutFees
import com.circaso.ramp.domain.support.PersonHolds
import com.circaso.ramp.domain.support.PersonKeys
import com.circaso.ramp.domain.support.PinGuard
import com.circaso.ramp.domain.support.Presence
import com.circaso.ramp.domain.support.PricingBook
import com.circaso.ramp.domain.support.ProviderBalancesReader
import com.circaso.ramp.domain.support.PurchaseRouting
import com.circaso.ramp.domain.support.RecoveryCheckBook
import com.circaso.ramp.domain.support.Releases
import com.circaso.ramp.domain.support.RoutingSimulator
import com.circaso.ramp.domain.support.SaleFlow
import com.circaso.ramp.domain.support.SaleFunding
import com.circaso.ramp.domain.support.SalePayouts
import com.circaso.ramp.domain.support.SaleRefunds
import com.circaso.ramp.domain.support.SecurityCodes
import com.circaso.ramp.domain.support.SecurityViews
import com.circaso.ramp.domain.support.SessionRestorer
import com.circaso.ramp.domain.support.SettingsBook
import com.circaso.ramp.domain.support.StepUp
import com.circaso.ramp.domain.support.TestPayouts
import com.circaso.ramp.domain.support.Verifications
import com.circaso.ramp.domain.support.WithdrawalLock
import com.circaso.ramp.domain.support.WithdrawalSends
import com.circaso.ramp.domain.usecases.AddPayoutNumber
import com.circaso.ramp.domain.usecases.AddWithdrawalDestination
import com.circaso.ramp.domain.usecases.AgreeToPartner
import com.circaso.ramp.domain.usecases.AgreeToPartnerKyc
import com.circaso.ramp.domain.usecases.AnnounceVerifications
import com.circaso.ramp.domain.usecases.ApplyAsMerchant
import com.circaso.ramp.domain.usecases.AskWhetherPaid
import com.circaso.ramp.domain.usecases.BlockUser
import com.circaso.ramp.domain.usecases.CallbackSigningSecret
import com.circaso.ramp.domain.usecases.CanCheckRecovery
import com.circaso.ramp.domain.usecases.CancelOrder
import com.circaso.ramp.domain.usecases.CancelPartnerPurchase
import com.circaso.ramp.domain.usecases.CancelPartnerSale
import com.circaso.ramp.domain.usecases.ChangePin
import com.circaso.ramp.domain.usecases.CheckVerifiedReset
import com.circaso.ramp.domain.usecases.ClearPersonHold
import com.circaso.ramp.domain.usecases.ConfirmPartnerKycStanding
import com.circaso.ramp.domain.usecases.ConfirmPartnerPurchase
import com.circaso.ramp.domain.usecases.ConfirmRecoveryMatch
import com.circaso.ramp.domain.usecases.CreateQuote
import com.circaso.ramp.domain.usecases.DecideMerchant
import com.circaso.ramp.domain.usecases.EndSessions
import com.circaso.ramp.domain.usecases.FindSaleDeposit
import com.circaso.ramp.domain.usecases.FindSaleSeller
import com.circaso.ramp.domain.usecases.FinishPasskeyRegistration
import com.circaso.ramp.domain.usecases.FinishPasskeySignIn
import com.circaso.ramp.domain.usecases.GetCashOutStanding
import com.circaso.ramp.domain.usecases.GetEarnings
import com.circaso.ramp.domain.usecases.GetEngineSettings
import com.circaso.ramp.domain.usecases.GetKesWithdrawal
import com.circaso.ramp.domain.usecases.GetKnownPartnerKycStanding
import com.circaso.ramp.domain.usecases.GetMerchant
import com.circaso.ramp.domain.usecases.GetMerchantEmail
import com.circaso.ramp.domain.usecases.GetMerchantPerformance
import com.circaso.ramp.domain.usecases.GetMerchantSecurity
import com.circaso.ramp.domain.usecases.GetMerchantSummary
import com.circaso.ramp.domain.usecases.GetMerchantVerification
import com.circaso.ramp.domain.usecases.GetNotificationChoices
import com.circaso.ramp.domain.usecases.GetOrder
import com.circaso.ramp.domain.usecases.GetPartnerConsent
import com.circaso.ramp.domain.usecases.GetPartnerKyc
import com.circaso.ramp.domain.usecases.GetPartnerPurchase
import com.circaso.ramp.domain.usecases.GetPartnerSale
import com.circaso.ramp.domain.usecases.GetPersonHold
import com.circaso.ramp.domain.usecases.GetPricingSettings
import com.circaso.ramp.domain.usecases.GetRampOverview
import com.circaso.ramp.domain.usecases.GetRampStatus
import com.circaso.ramp.domain.usecases.GetRates
import com.circaso.ramp.domain.usecases.GetRecoveryResult
import com.circaso.ramp.domain.usecases.GetRoutingDecision
import com.circaso.ramp.domain.usecases.GetSecuritySettings
import com.circaso.ramp.domain.usecases.GetSettings
import com.circaso.ramp.domain.usecases.GetStatement
import com.circaso.ramp.domain.usecases.GetTestPayout
import com.circaso.ramp.domain.usecases.GetTopUp
import com.circaso.ramp.domain.usecases.GetUserKyc
import com.circaso.ramp.domain.usecases.GetUserVerifications
import com.circaso.ramp.domain.usecases.GetWithdrawal
import com.circaso.ramp.domain.usecases.GivePurchaseMpesaCode
import com.circaso.ramp.domain.usecases.GoOffline
import com.circaso.ramp.domain.usecases.GoOnline
import com.circaso.ramp.domain.usecases.HandleKycNotification
import com.circaso.ramp.domain.usecases.HandlePaymentCallback
import com.circaso.ramp.domain.usecases.HandlePayoutCallback
import com.circaso.ramp.domain.usecases.HandleSaleTransfer
import com.circaso.ramp.domain.usecases.HasOpenOrder
import com.circaso.ramp.domain.usecases.KeepVerifiedOwner
import com.circaso.ramp.domain.usecases.ListBlocks
import com.circaso.ramp.domain.usecases.ListCollectionProviders
import com.circaso.ramp.domain.usecases.ListKesWithdrawals
import com.circaso.ramp.domain.usecases.ListKycProviders
import com.circaso.ramp.domain.usecases.ListMerchantOrders
import com.circaso.ramp.domain.usecases.ListMerchants
import com.circaso.ramp.domain.usecases.ListOrders
import com.circaso.ramp.domain.usecases.ListPasskeys
import com.circaso.ramp.domain.usecases.ListPayoutNumbers
import com.circaso.ramp.domain.usecases.ListPreviewAccess
import com.circaso.ramp.domain.usecases.ListReviewOrders
import com.circaso.ramp.domain.usecases.ListRoutingDecisions
import com.circaso.ramp.domain.usecases.ListStaffMerchantOrders
import com.circaso.ramp.domain.usecases.ListStaffWithdrawals
import com.circaso.ramp.domain.usecases.ListTopUps
import com.circaso.ramp.domain.usecases.ListWithdrawalDestinations
import com.circaso.ramp.domain.usecases.ListWithdrawals
import com.circaso.ramp.domain.usecases.LockWithdrawals
import com.circaso.ramp.domain.usecases.OpenPartnerKycPage
import com.circaso.ramp.domain.usecases.PromptPartnerPurchase
import com.circaso.ramp.domain.usecases.PruneRoutingLog
import com.circaso.ramp.domain.usecases.QueueDailySummaries
import com.circaso.ramp.domain.usecases.QuotePartnerPurchase
import com.circaso.ramp.domain.usecases.QuotePartnerSale
import com.circaso.ramp.domain.usecases.ReleaseOrders
import com.circaso.ramp.domain.usecases.RemovePasskey
import com.circaso.ramp.domain.usecases.RemovePayoutNumber
import com.circaso.ramp.domain.usecases.RemoveWithdrawalDestination
import com.circaso.ramp.domain.usecases.ReplayFrames
import com.circaso.ramp.domain.usecases.RequestSecurityCode
import com.circaso.ramp.domain.usecases.RequestSignInCode
import com.circaso.ramp.domain.usecases.ResetMerchantVerification
import com.circaso.ramp.domain.usecases.ResetVerification
import com.circaso.ramp.domain.usecases.ResetVerifiedAccount
import com.circaso.ramp.domain.usecases.ResolveOrder
import com.circaso.ramp.domain.usecases.ResolveSession
import com.circaso.ramp.domain.usecases.RestoreSessions
import com.circaso.ramp.domain.usecases.RotateCallback
import com.circaso.ramp.domain.usecases.RunRechecks
import com.circaso.ramp.domain.usecases.SendMerchantAlerts
import com.circaso.ramp.domain.usecases.SetMerchantOffers
import com.circaso.ramp.domain.usecases.SetMerchantTier
import com.circaso.ramp.domain.usecases.SetNotificationChoices
import com.circaso.ramp.domain.usecases.SetPayoutAccount
import com.circaso.ramp.domain.usecases.SetPreviewAccess
import com.circaso.ramp.domain.usecases.SetWebhookSecret
import com.circaso.ramp.domain.usecases.SettleFees
import com.circaso.ramp.domain.usecases.SignOut
import com.circaso.ramp.domain.usecases.SimulateRouting
import com.circaso.ramp.domain.usecases.StartMerchantKyc
import com.circaso.ramp.domain.usecases.StartOffRamp
import com.circaso.ramp.domain.usecases.StartOnRamp
import com.circaso.ramp.domain.usecases.StartPartnerPurchase
import com.circaso.ramp.domain.usecases.StartPartnerSale
import com.circaso.ramp.domain.usecases.StartPasskeyRegistration
import com.circaso.ramp.domain.usecases.StartPasskeySignIn
import com.circaso.ramp.domain.usecases.StartRecoveryCheck
import com.circaso.ramp.domain.usecases.StartStepUp
import com.circaso.ramp.domain.usecases.StartTestPayout
import com.circaso.ramp.domain.usecases.StartTopUp
import com.circaso.ramp.domain.usecases.StartUserKyc
import com.circaso.ramp.domain.usecases.StorePaymentAccount
import com.circaso.ramp.domain.usecases.SweepOrders
import com.circaso.ramp.domain.usecases.SweepRecoveryChecks
import com.circaso.ramp.domain.usecases.SweepSales
import com.circaso.ramp.domain.usecases.SweepVerifications
import com.circaso.ramp.domain.usecases.TellPartnerKycMoved
import com.circaso.ramp.domain.usecases.TellPartnerPurchaseMoved
import com.circaso.ramp.domain.usecases.TellPartnerSaleMoved
import com.circaso.ramp.domain.usecases.UnblockUser
import com.circaso.ramp.domain.usecases.UnlockWithdrawals
import com.circaso.ramp.domain.usecases.UpdateEngineSettings
import com.circaso.ramp.domain.usecases.UpdatePricingSettings
import com.circaso.ramp.domain.usecases.UpdateSecuritySettings
import com.circaso.ramp.domain.usecases.UpdateSettings
import com.circaso.ramp.domain.usecases.VerifySignInCode
import com.circaso.ramp.domain.usecases.WithdrawFloat
import com.circaso.ramp.domain.usecases.WithdrawKes
import com.circaso.ramp.presentation.api.CashOutOrderListenerImpl
import com.circaso.ramp.presentation.api.CashOutPolicyImpl
import com.circaso.ramp.presentation.api.PartnerKycListenerImpl
import com.circaso.ramp.presentation.api.PartnerKycPolicyImpl
import com.circaso.ramp.presentation.api.RampAdminImpl
import com.circaso.ramp.presentation.api.RampCollectionNotifications
import com.circaso.ramp.presentation.api.RampEngineAdminImpl
import com.circaso.ramp.presentation.api.RampImpl
import com.circaso.ramp.presentation.api.RampKycNotifications
import com.circaso.ramp.presentation.api.RampRatesAdminImpl
import com.circaso.ramp.presentation.api.RampRealtimeReplay
import com.circaso.ramp.presentation.api.RampSaleDepositsImpl
import com.circaso.ramp.presentation.api.RampSecurityAdminImpl
import com.circaso.ramp.presentation.api.RecoveryChecksImpl
import com.circaso.ramp.presentation.api.TopUpListenerImpl
import com.circaso.ramp.presentation.controllers.merchantController
import com.circaso.ramp.presentation.controllers.partnerConsentController
import com.circaso.ramp.presentation.controllers.partnerKycController
import com.circaso.ramp.presentation.controllers.partnerPurchaseController
import com.circaso.ramp.presentation.controllers.rampController
import com.circaso.ramp.presentation.events.WalletEventHandler
import com.circaso.ramp.presentation.services.KesWithdrawalService
import com.circaso.ramp.presentation.services.MerchantAuthService
import com.circaso.ramp.presentation.services.MerchantService
import com.circaso.ramp.presentation.services.PartnerKycService
import com.circaso.ramp.presentation.services.PartnerPurchaseService
import com.circaso.ramp.presentation.services.PartnerSaleService
import com.circaso.ramp.presentation.services.RampAdminService
import com.circaso.ramp.presentation.services.RampEngineService
import com.circaso.ramp.presentation.services.RampEventsService
import com.circaso.ramp.presentation.services.RampOpsJobsService
import com.circaso.ramp.presentation.services.RampRatesService
import com.circaso.ramp.presentation.services.RampSecurityService
import com.circaso.ramp.presentation.services.RampService
import com.circaso.ramp.presentation.services.RecoveryCheckService
import com.circaso.ramp.presentation.services.SaleDepositService
import com.circaso.ramp.presentation.services.SecurityService
import com.circaso.ramp.presentation.services.WithdrawalService
import com.circaso.shared.EventSubscription
import com.circaso.shared.Network
import com.circaso.shared.RealtimeModule
import com.circaso.shared.WalletNetwork
import com.circaso.wallet.api.RampSaleDeposits
import com.circaso.web.RouteContributor
import kotlinx.coroutines.withContext
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.module
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlin.random.Random

/** Schema `ramp`: its tables, its Flyway scripts and its outbox. */
internal val rampDatabaseSpec =
    DatabaseModuleSpec(
        schema = "ramp",
        tables =
            listOf(
                SettingsTable,
                PreviewAccessTable,
                MerchantsTable,
                MerchantSessionsTable,
                MerchantWalletsTable,
                RevenueWalletsTable,
                MerchantCredentialsTable,
                QuotesTable,
                OrdersTable,
                ReservationsTable,
                CommissionsTable,
                FeeSettlementsTable,
                RealtimeTable,
                VerificationsTable,
                BlocksTable,
                RecoveryChecksTable,
                OrderEventsTable,
                EngineSettingsTable,
                EngineSettingsHistoryTable,
                RoutingDecisionsTable,
                PayoutHoldsTable,
                TestPayoutsTable,
                TopUpsTable,
                WithdrawalDestinationsTable,
                WithdrawalsTable,
                PayoutNumbersTable,
                KesWithdrawalsTable,
                MerchantPasskeysTable,
                MerchantSecurityTable,
                MerchantAlertsTable,
                SecuritySettingsTable,
            ),
        migrationsLocation = "classpath:db/ramp",
        outbox = true,
    )

private const val REDIS_PREFIX = "rmp"
private val SWEEP_INTERVAL: Duration = Duration.ofSeconds(30)
private val PURGE_INTERVAL: Duration = Duration.ofMinutes(5)
private val END_SESSIONS_INTERVAL: Duration = Duration.ofMinutes(1)
private val VERIFICATIONS_INTERVAL: Duration = Duration.ofMinutes(2)

/** How often users' recent live verifications are said again (`ramp.UserVerificationChanged`, the verified badge). */
private val ANNOUNCE_VERIFICATIONS_INTERVAL: Duration = Duration.ofHours(6)
private val RELEASE_INTERVAL: Duration = Duration.ofSeconds(5)
private val SETTLE_INTERVAL: Duration = Duration.ofMinutes(10)
private val PRUNE_ROUTING_INTERVAL: Duration = Duration.ofHours(1)
private val PAYOUTS_INTERVAL: Duration = Duration.ofSeconds(10)
private val ALERTS_INTERVAL: Duration = Duration.ofSeconds(15)
private val DAILY_SUMMARIES_INTERVAL: Duration = Duration.ofHours(1)

/** Runs [job] once per network, each with that network as the coroutine's (decision 2026-11-18). */
private suspend fun onEachNetwork(job: suspend (Network) -> Int): Int =
    Network.entries.sumOf { network -> withContext(WalletNetwork(network)) { job(network) } }

/**
 * The ramp's Koin bindings: data, domain, presentation, its `api` (and the staff contract the ops module calls), the
 * listener integrations ring for a payment callback, its replay and its jobs.
 *
 * It reads no setting from the environment (decision 2026-11-18): everything staff can change lives in
 * `ramp.settings`, the collections and KYC providers included (decision 2026-11-22: integrations offers every
 * provider at once, and the ramp names the one the network's row says on each call). The one secret is
 * `RAMP_CREDENTIALS_MASTER_KEY`: the master half of the credential envelope, read when a merchant stores or unlocks a
 * payment account, and what the KYC identity key's own key is derived from, read when a live verification is
 * approved; the server starts without it.
 *
 * Both processes load the module. The app runs the routes, the callback and KYC listeners and the `ScheduledJob`s;
 * the ops
 * process runs the two `OpsJob`s, `ramp.release` and `ramp.settle-fees`, because only it can sign for the wallets
 * (decision 2026-11-22). The treasury they sign with is the real one where custody is Circle, and the named stand-in
 * (`DEV_TREASURY`) with `log` or `fake`; in the app's processes there is neither and the jobs are never collected.
 */
fun rampModule(config: Config): Module =
    module {
        val clock = Clock.systemUTC()
        // This process's name in `rmp:session:{merchantId}`: new on every start, so a restart holds nobody's keys.
        val nodeId = UUID.randomUUID().toString()

        // data
        single(named("ramp.spec")) { rampDatabaseSpec }
        single(named("ramp.database")) { get<Databases>().scope(rampDatabaseSpec.schema) }
        single<Transactor> { DatabaseTransactor(get(named("ramp.database"))) }
        single<RampOutbox> { RampOutboxImpl(get(named("ramp.database"))) }
        single<SettingsRepository> { SettingsRepositoryImpl(get(named("ramp.database"))) }
        single<PreviewAccessRepository> { PreviewAccessRepositoryImpl(get(named("ramp.database"))) }
        single<MerchantRepository> { MerchantRepositoryImpl(get(named("ramp.database"))) }
        single<MerchantWalletRepository> { MerchantWalletRepositoryImpl(get(named("ramp.database"))) }
        single<RevenueWalletRepository> { RevenueWalletRepositoryImpl(get(named("ramp.database"))) }
        single<CredentialRepository> { CredentialRepositoryImpl(get(named("ramp.database"))) }
        single<SessionRepository> { SessionRepositoryImpl(get(named("ramp.database"))) }
        single<QuoteRepository> { QuoteRepositoryImpl(get(named("ramp.database"))) }
        single<OrderRepository> { OrderRepositoryImpl(get(named("ramp.database"))) }
        single<PayoutHoldRepository> { PayoutHoldRepositoryImpl(get(named("ramp.database"))) }
        single<TestPayoutRepository> { TestPayoutRepositoryImpl(get(named("ramp.database"))) }
        single<TopUpRepository> { TopUpRepositoryImpl(get(named("ramp.database"))) }
        single<WithdrawalDestinationRepository> { WithdrawalDestinationRepositoryImpl(get(named("ramp.database"))) }
        single<WithdrawalRepository> { WithdrawalRepositoryImpl(get(named("ramp.database"))) }
        single<PayoutNumberRepository> { PayoutNumberRepositoryImpl(get(named("ramp.database"))) }
        single<KesWithdrawalRepository> { KesWithdrawalRepositoryImpl(get(named("ramp.database"))) }
        single<EvmAddresses> { Eip55Addresses() }
        // Merchant security (2026-11-24): passkeys, alerts, the lock.
        single<PasskeyRepository> { PasskeyRepositoryImpl(get(named("ramp.database"))) }
        single<MerchantSecurityRepository> { MerchantSecurityRepositoryImpl(get(named("ramp.database"))) }
        single<MerchantAlertRepository> { MerchantAlertRepositoryImpl(get(named("ramp.database"))) }
        single<SecuritySettingsRepository> { SecuritySettingsRepositoryImpl(get(named("ramp.database"))) }
        single<CeremonyStore> { RedisCeremonies(get<RedisScopes>().scope(REDIS_PREFIX)) }
        // The relying party is merchants.circaso.com; on a developer's machine, localhost (the portal's dev server).
        single<PasskeyCeremonies> { if (config.environment.isLocal) YubicoPasskeys.local() else YubicoPasskeys() }
        single<LockLinks> {
            val secrets = get<Secrets>()
            HmacLockLinks(masterKey = { EnvelopeVault.masterKey(secrets.get(EnvelopeVault.MASTER_KEY_SECRET)) })
        }
        single<ReservationRepository> { ReservationRepositoryImpl(get(named("ramp.database"))) }
        single<CommissionRepository> { CommissionRepositoryImpl(get(named("ramp.database"))) }
        single<SettlementRepository> { SettlementRepositoryImpl(get(named("ramp.database"))) }
        single<StatementRepository> { StatementRepositoryImpl(get(named("ramp.database"))) }
        single<InsightRepository> { InsightRepositoryImpl(get(named("ramp.database"))) }
        single<VerificationRepository> { VerificationRepositoryImpl(get(named("ramp.database"))) }
        single<RecoveryCheckRepository> { RecoveryCheckRepositoryImpl(get(named("ramp.database"))) }
        single<BlockRepository> { BlockRepositoryImpl(get(named("ramp.database"))) }
        single<OrderEventRepository> { OrderEventRepositoryImpl(get(named("ramp.database"))) }
        single<EngineSettingsRepository> { EngineSettingsRepositoryImpl(get(named("ramp.database"))) }
        single<PricingSettingsRepository> { PricingRepositoryImpl(get(named("ramp.database"))) }
        single<RoutingLogRepository> { RoutingLogRepositoryImpl(get(named("ramp.database"))) }
        single<PromptTransport> { HttpPromptTransport() }
        single<RampCounters> { RedisCounters(get<RedisScopes>().scope(REDIS_PREFIX)) }
        single<PinAttempts> { RedisPinAttempts(get<RedisScopes>().scope(REDIS_PREFIX)) }
        single<SignInCodes> { RedisSignInCodes(get<RedisScopes>().scope(REDIS_PREFIX)) }
        single<TradingSessions> { NodeTradingSessions(get<RedisScopes>().scope(REDIS_PREFIX), nodeId, clock) }
        single<OnlineSessionCopies> {
            val secrets = get<Secrets>()
            RedisOnlineSessionCopies(
                redis = get<RedisScopes>().scope(REDIS_PREFIX),
                masterKey = { EnvelopeVault.masterKey(secrets.get(EnvelopeVault.MASTER_KEY_SECRET)) },
                clock = clock,
            )
        }
        single { SessionRestorer(get(), get(), get(), get(), clock) }
        single {
            RealtimeFramesImpl(
                get<RedisScopes>().scope(REDIS_PREFIX),
                get(named("ramp.database")),
                get(),
                clock,
            )
        }
        single<FrameSender> { get<RealtimeFramesImpl>() }
        single<RealtimeLog> { get<RealtimeFramesImpl>() }
        single<CredentialVault> {
            val secrets = get<Secrets>()
            EnvelopeVault(masterKey = { EnvelopeVault.masterKey(secrets.get(EnvelopeVault.MASTER_KEY_SECRET)) })
        }
        single<WebhookSecretVault> {
            val secrets = get<Secrets>()
            MasterKeyWebhookSecrets(
                masterKey = { EnvelopeVault.masterKey(secrets.get(EnvelopeVault.MASTER_KEY_SECRET)) },
            )
        }
        single<RampTokens> { SecureTokens() }
        single<IdentityKeys> {
            val secrets = get<Secrets>()
            HmacIdentityKeys(masterKey = { EnvelopeVault.masterKey(secrets.get(EnvelopeVault.MASTER_KEY_SECRET)) })
        }
        single<Pricing> { RatePricing(get(), get(), clock) }
        single<RampAlerts> { LoggedAlerts() }
        single<UsdcContracts> {
            val koin = this
            SettingsUsdcContracts(setups = { koin.getOrNull<CustodySetups>() }, seeds = get())
        }

        // domain
        single { SettingsBook(get(), get(), get(), get(), clock) }
        single {
            Verifications(
                rows = get(),
                blocks = get(),
                providers = get(),
                identities = get(),
                settings = get(),
                transactor = get(),
                frames = get(),
                alerts = get(),
                outbox = get(),
                bus = get(),
                clock = clock,
            )
        }
        single<KycGate> { get<Verifications>() }
        single { HeldIdentities(get(), get(), get(), get(), get(), get(), get(), get(), clock) }
        single { RecoveryCheckBook(get(), get(), get(), get(), get(), get(), clock) }
        single { Gates(get(), get(), get()) }
        single { EngineBook(get(), get(), clock) }
        single { PricingBook(get(), get(), clock) }
        single { MerchantStatsBook(get(), get(), clock) }
        single { EngineFacts(get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        single {
            Engine(
                facts = get(),
                book = get(),
                merchants = get(),
                wallets = get(),
                reservations = get(),
                commissions = get(),
                orders = get(),
                transactor = get(),
                log = get(),
                random = Random.Default,
                clock = clock,
                payoutHolds = get(),
            )
        }
        single {
            OrderFlow(
                orders = get(),
                reservations = get(),
                merchants = get(),
                transactor = get(),
                outbox = get(),
                bus = get(),
                frames = get(),
                counters = get(),
                alerts = get(),
                providers = get(),
                sessions = get(),
                settings = get(),
                presence = get(),
                transport = get(),
                clock = clock,
            )
        }
        single { MerchantAlerts(get()) }
        single { StepUp(get(), get(), get(), get(), get(), clock) }
        single { SecurityViews(get(), get(), get()) }
        single { SecurityCodes(get(), get(), get()) }
        single {
            MerchantPasskeys(
                merchants = get(),
                passkeys = get(),
                credentials = get(),
                pins = get(),
                codes = get(),
                ceremonies = get(),
                store = get(),
                stepUp = get(),
                settings = get(),
                alerts = get(),
                transactor = get(),
                tokens = get(),
                clock = clock,
            )
        }
        single {
            WithdrawalLock(
                merchants = get(),
                links = get(),
                alertRows = get(),
                security = get(),
                withdrawals = get(),
                destinations = get(),
                reservations = get(),
                sessions = get(),
                presence = get(),
                alerts = get(),
                rampAlerts = get(),
                transactor = get(),
                clock = clock,
                payoutNumbers = get(),
            )
        }
        single {
            val koin = this
            AlertSender(
                rows = get(),
                merchants = get(),
                security = get(),
                email = get(),
                templates = koin.getOrNull<EmailTemplateIds>(),
                links = get(),
                settings = get(),
                clock = clock,
            )
        }
        single { DailySummaries(get(), get(), get(), clock) }
        single { Releases(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        // Selling (decision 2026-11-23).
        single { PayoutFees(get()) }
        single { CollectionFees(get()) }
        single<PayoutJournal> { LoggedPayoutJournal() }
        single { ProviderBalancesReader(get(), get(), get(), clock, get()) }
        single<KesFloat> { get<ProviderBalancesReader>() }
        single { SaleFlow(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        single { SalePayouts(get(), get(), get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        single { SaleFunding(get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        single { SaleRefunds(get(), get(), get(), get(), clock) }
        single { TestPayouts(get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        single { MerchantTopUps(get(), get(), get(), get(), get(), get(), get(), get(), clock, get(), get()) }
        single { FloatWallets(get(), get(), get(), get(), get(), clock) }
        single { FeeSweeps(get(), get(), get(), get(), get(), get(), get(), clock) }
        single {
            FloatWithdrawals(
                merchants = get(),
                wallets = get(),
                credentials = get(),
                pins = get(),
                destinations = get(),
                withdrawals = get(),
                reservations = get(),
                commissions = get(),
                float = get(),
                settings = get(),
                addresses = get(),
                transactor = get(),
                clock = clock,
                stepUp = get(),
                security = get(),
                alerts = get(),
            )
        }
        single { WithdrawalSends(get(), get(), get(), get(), get(), get(), clock, get()) }
        // M-Pesa withdrawals from the FinoQ payment wallet (2026-12-30).
        single {
            KesWithdrawals(
                merchants = get(),
                credentials = get(),
                pins = get(),
                sessions = get(),
                providers = get(),
                balances = get(),
                fees = get(),
                settings = get(),
                numbers = get(),
                withdrawals = get(),
                holds = get(),
                transactor = get(),
                clock = clock,
                stepUp = get(),
                security = get(),
                alerts = get(),
                rampAlerts = get(),
                journal = get(),
            )
        }
        single {
            MerchantViews(
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                clock,
                get(),
                get(),
                get(),
            )
        }
        single { PinGuard(get(), get()) }
        single { Presence(get(), get(), get(), clock, get()) }
        single {
            val koin = this
            PartnerRoute(
                findTopUps = { koin.getOrNull<PartnerTopUps>() },
                find = { koin.getOrNull<PartnerCashOut>() },
            )
        }
        single { QuotePartnerSale(get()) }
        single { StartPartnerSale(get(), get(), get(), clock) }
        single { GetPartnerSale(get()) }
        single { CancelPartnerSale(get()) }
        single { GetPartnerConsent(get()) }
        single { AgreeToPartner(get()) }
        single { GetCashOutStanding(get()) }
        single { TellPartnerSaleMoved(get()) }
        single { QuotePartnerPurchase(get()) }
        single { StartPartnerPurchase(get(), get(), get(), clock) }
        single { GetPartnerPurchase(get()) }
        single { CancelPartnerPurchase(get()) }
        single { PromptPartnerPurchase(get()) }
        single { ConfirmPartnerPurchase(get()) }
        single { GivePurchaseMpesaCode(get()) }
        single { TellPartnerPurchaseMoved(get()) }
        single { AskWhetherPaid(get()) }
        single { GetRampStatus(get(), get(), get(), get(), get(), get()) }
        single { StartUserKyc(get(), get(), get()) }
        single { GetUserKyc(get(), get(), get()) }
        single { StartMerchantKyc(get(), get(), get()) }
        single { HandleKycNotification(get(), get(), get(), get(), get()) }
        single { SweepVerifications(get(), get(), get(), clock) }
        single { CanCheckRecovery(get()) }
        single { StartRecoveryCheck(get(), get(), get(), get(), get(), clock) }
        single { GetRecoveryResult(get(), get(), get()) }
        single { ConfirmRecoveryMatch(get(), get()) }
        single { SweepRecoveryChecks(get(), get(), clock) }
        single { GetUserVerifications(get(), get()) }
        single { GetMerchantVerification(get(), get()) }
        single { ListBlocks(get()) }
        single { BlockUser(get(), get(), get(), get(), get(), get(), clock) }
        single { UnblockUser(get(), get(), get()) }
        single { ResetVerification(get()) }
        single { AnnounceVerifications(get(), get(), get(), get(), clock) }
        single { ResetMerchantVerification(get(), get()) }
        single { KeepVerifiedOwner(get(), get()) }
        single { ResetVerifiedAccount(get(), get()) }
        single { CheckVerifiedReset(get(), get()) }
        single { ListKycProviders(get()) }
        single { CreateQuote(get(), get(), get(), get(), clock, get(), get()) }
        single { PurchaseRouting(get(), get(), get(), clock) }
        single { StartOnRamp(get(), get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        single { GetOrder(get(), get()) }
        single { ListOrders(get(), get(), get()) }
        single { CancelOrder(get(), get(), get(), get()) }
        single { StartOffRamp(get(), get(), get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        single { HandleSaleTransfer(get(), get(), get(), get(), get()) }
        single { HandlePayoutCallback(get(), get(), get(), get(), get()) }
        single { SweepSales(get(), get(), get(), get(), clock) }
        single { ResolveOrder(get(), get(), get(), get(), clock) }
        single { RunRechecks(get(), get(), get(), get()) }
        single { SetPayoutAccount(get(), get(), clock, get(), get(), get(), get()) }
        single { StartTestPayout(get()) }
        single { GetTestPayout(get()) }
        single { StartTopUp(get()) }
        single { ListWithdrawalDestinations(get()) }
        single { AddWithdrawalDestination(get()) }
        single { RemoveWithdrawalDestination(get()) }
        single { WithdrawFloat(get()) }
        single { ListWithdrawals(get()) }
        single { GetWithdrawal(get()) }
        single { ListStaffWithdrawals(get(), get(), get()) }
        single { WithdrawalService(get(), get(), get(), get(), get(), get()) }
        single { ListPayoutNumbers(get()) }
        single { AddPayoutNumber(get()) }
        single { RemovePayoutNumber(get()) }
        single { WithdrawKes(get()) }
        single { ListKesWithdrawals(get()) }
        single { GetKesWithdrawal(get()) }
        single { KesWithdrawalService(get(), get(), get(), get(), get(), get()) }
        single { GetTopUp(get()) }
        single { ListTopUps(get()) }
        single { HandlePaymentCallback(get(), get(), get(), get(), get()) }
        single { SweepOrders(get(), get(), clock) }
        single { ReplayFrames(get()) }
        single { HasOpenOrder(get()) }
        single { RequestSignInCode(get(), get(), get()) }
        single { VerifySignInCode(get(), get(), get(), get(), get(), clock, get()) }
        single { ResolveSession(get(), get(), clock) }
        single { SignOut(get(), get(), get(), clock) }
        single { GetMerchant(get(), get(), get(), get(), get(), get()) }
        single { ApplyAsMerchant(get(), get()) }
        single {
            StorePaymentAccount(
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                clock,
                get(),
                get(),
                get(),
            )
        }
        single { RotateCallback(get(), get(), get(), get()) }
        single { SetWebhookSecret(get(), get(), get(), clock) }
        single { CallbackSigningSecret(get(), get()) }
        single { GoOnline(get(), get(), get(), get(), get(), get(), get(), get(), clock, get()) }
        single { GoOffline(get(), clock) }
        single { ChangePin(get(), get(), clock, get(), get(), get()) }
        single { ListPasskeys(get()) }
        single { RequestSecurityCode(get()) }
        single { StartPasskeyRegistration(get()) }
        single { FinishPasskeyRegistration(get()) }
        single { RemovePasskey(get()) }
        single { StartStepUp(get()) }
        single { StartPasskeySignIn(get()) }
        single { FinishPasskeySignIn(get(), get(), get(), get(), get(), get(), clock) }
        single { GetNotificationChoices(get()) }
        single { SetNotificationChoices(get(), clock) }
        single { LockWithdrawals(get()) }
        single { UnlockWithdrawals(get(), get()) }
        single { GetMerchantSecurity(get(), get(), get(), get()) }
        single { GetSecuritySettings(get()) }
        single { UpdateSecuritySettings(get(), clock) }
        single { SendMerchantAlerts(get()) }
        single { QueueDailySummaries(get()) }
        single { ListMerchantOrders(get()) }
        single { EndSessions(get(), get(), get(), clock, get(), get(), get()) }
        single { RestoreSessions(get(), get(), clock) }
        single { GetEarnings(get(), get(), get(), clock) }
        single { GetStatement(get(), clock) }
        single { ListMerchants(get(), get(), get(), get()) }
        single { GetMerchantEmail(get()) }
        single { DecideMerchant(get(), get(), get(), get(), get(), get(), clock) }
        single { GetSettings(get(), get()) }
        single { UpdateSettings(get(), get(), get(), get(), clock) }
        single { ListCollectionProviders(get()) }
        single { ListPreviewAccess(get()) }
        single { SetPreviewAccess(get(), clock) }
        single { ListReviewOrders(get(), get()) }
        single { MerchantInsights(get(), get()) }
        single { GetRampOverview(get(), get(), get(), clock, get()) }
        single {
            GetMerchantSummary(get(), get(), get(), get(), get(), get(), get(), get(), get(), clock, get(), get())
        }
        single { ListStaffMerchantOrders(get(), get()) }
        single { GetEngineSettings(get(), get()) }
        single { UpdateEngineSettings(get(), get(), clock) }
        single { GetPricingSettings(get(), get()) }
        single { UpdatePricingSettings(get(), get(), get(), clock) }
        single { GetRates(get(), get(), get(), clock) }
        single { ListRoutingDecisions(get(), get()) }
        single { GetRoutingDecision(get()) }
        single { RoutingSimulator(get(), get(), get(), get(), get(), clock) }
        single { SimulateRouting(get()) }
        single { SetMerchantTier(get(), get(), get(), get()) }
        single { GetMerchantPerformance(get(), get(), get()) }
        single { SetMerchantOffers(get(), get()) }
        single { PruneRoutingLog(get(), get(), clock) }
        // The treasury only the ops process has: Circle's where custody is Circle, the named stand-in otherwise.
        single { ReleaseOrders(treasury(), get(), get(), get(), clock, get(), get()) }
        single { SettleFees(treasury(), get()) }

        // presentation
        single { PartnerSaleService(get(), get(), get(), get(), get()) }
        // Payments asks and tells these (E3): it never depends on the ramp.
        partnerKyc(clock)
        single<CashOutPolicy> { CashOutPolicyImpl(get()) }
        single<CashOutOrderListener> { CashOutOrderListenerImpl(get()) }
        single { PartnerPurchaseService(get(), get(), get(), get(), get()) }
        single<TopUpListener> { TopUpListenerImpl(get()) }
        single {
            RampService(
                getStatus = get(),
                createQuote = get(),
                startOnRamp = get(),
                getOrder = get(),
                listOrders = get(),
                cancelOrder = get(),
                startUserKyc = get(),
                getUserKyc = get(),
                startOffRamp = get(),
                quotePartnerSale = get(),
                startPartnerSale = get(),
                getPartnerSale = get(),
                cancelPartnerSale = get(),
                quotePartnerPurchase = get(),
                startPartnerPurchase = get(),
                getPartnerPurchase = get(),
                cancelPartnerPurchase = get(),
            )
        }
        single { MerchantAuthService(get(), get(), get(), get()) }
        single {
            MerchantService(
                getMerchant = get(),
                applyAsMerchant = get(),
                storePaymentAccount = get(),
                rotateCallbackUseCase = get(),
                goOnlineUseCase = get(),
                goOfflineUseCase = get(),
                changePinUseCase = get(),
                listMerchantOrders = get(),
                getEarnings = get(),
                getStatement = get(),
                startMerchantKyc = get(),
                getMerchantPerformance = get(),
                setMerchantOffers = get(),
                setPayoutAccount = get(),
                startTestPayout = get(),
                getTestPayout = get(),
                setWebhookSecret = get(),
                startTopUp = get(),
                getTopUp = get(),
                listTopUps = get(),
            )
        }
        single { RampEngineService(get(), get(), get(), get(), get(), get(), get(), get()) }
        single {
            RampEventsService(
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
            )
        }
        single { RampOpsJobsService(get(), get()) }
        single {
            RampAdminService(
                listMerchants = get(),
                getMerchantEmail = get(),
                decideMerchant = get(),
                getSettings = get(),
                updateSettingsUseCase = get(),
                listPreviewAccess = get(),
                setPreviewAccessUseCase = get(),
                listReviewOrders = get(),
                listCollectionProviders = get(),
                getRampOverview = get(),
                getMerchantSummary = get(),
                listStaffMerchantOrders = get(),
                listKycProviders = get(),
                getUserVerifications = get(),
                getMerchantVerification = get(),
                listBlocks = get(),
                blockUser = get(),
                unblockUser = get(),
                resetVerification = get(),
                resetMerchantVerificationUseCase = get(),
                keepVerifiedOwner = get(),
                resetVerifiedAccount = get(),
                checkVerifiedReset = get(),
                getPersonHold = get(),
                clearPersonHold = get(),
                resolveOrder = get(),
                listStaffWithdrawals = get(),
            )
        }
        single {
            SecurityService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get())
        }
        single { RampSecurityService(get(), get(), get(), get(), get(), get()) }
        single<RampSecurityAdmin> { RampSecurityAdminImpl(get()) }
        single<RouteContributor>(named("ramp.routes")) {
            val ramp = get<RampService>()
            val auth = get<MerchantAuthService>()
            val merchants = get<MerchantService>()
            val security = get<SecurityService>()
            val sales = get<PartnerSaleService>()
            val purchases = get<PartnerPurchaseService>()
            val checks = get<PartnerKycService>()
            RouteContributor { route ->
                route.rampController(ramp)
                route.partnerConsentController(sales)
                route.partnerPurchaseController(purchases)
                route.partnerKycController(checks)
                route.merchantController(auth, merchants, get(), security, get())
            }
        }
        single<Ramp> { RampImpl(get()) }
        // Cash Out carries no wallet fee (decision 2026-11-24): the wallet asks what funds an open sale.
        single { FindSaleDeposit(get(), get(), clock) }
        single { FindSaleSeller(get()) }
        single { SaleDepositService(get(), get()) }
        // Named, because payments binds its own beside it (2026-12-31); the wallet asks every one there is.
        single<RampSaleDeposits>(named("ramp.sale-deposits")) { RampSaleDepositsImpl(get()) }
        single<RampAdmin> { RampAdminImpl(get(), getOrNull()) }
        single<RampEngineAdmin> { RampEngineAdminImpl(get()) }
        single { RampRatesService(get(), get(), get()) }
        single<RampRatesAdmin> { RampRatesAdminImpl(get()) }
        single<CollectionNotifications> { RampCollectionNotifications(get()) }
        // identity:api's RecoveryChecks, for account recovery (2026-12-31)
        single { RecoveryCheckService(get(), get(), get(), get()) }
        single<RecoveryChecks> { RecoveryChecksImpl(get()) }
        single<KycNotifications> { RampKycNotifications(get()) }
        single(named("ramp.replay")) { RealtimeModule(RampFrames.MODULE, RampRealtimeReplay(get())) }
        // The off-ramp: a confirmed W4 transfer that names a ramp order funds a sale (decision 2026-11-23).
        single<EventSubscription>(named("ramp.wallet-events")) { WalletEventHandler(get()).subscription() }

        // the app's jobs
        single(named("ramp.expire-orders")) {
            val events = get<RampEventsService>()
            ScheduledJob("ramp.expire-orders", SWEEP_INTERVAL) { onEachNetwork { events.sweep(it) } }
        }
        single(named("ramp.payouts")) {
            val events = get<RampEventsService>()
            ScheduledJob("ramp.payouts", PAYOUTS_INTERVAL) {
                onEachNetwork { events.sweepSales(it) } + events.rechecksAndTests()
            }
        }
        single(named("ramp.end-sessions")) {
            val events = get<RampEventsService>()
            ScheduledJob("ramp.end-sessions", END_SESSIONS_INTERVAL) {
                events.endSessions().also { events.lastSessionTally().takeIf { it.any }?.let(::logSessions) }
            }
        }
        // Merchants stay online through a restart (2026-11-24): their sessions are restored before the jobs start.
        single(named("ramp.restore-sessions")) {
            val events = get<RampEventsService>()
            StartupJob("ramp.restore-sessions") { logSessions(events.restoreSessions()) }
        }
        single(named("ramp.sweep-verifications")) {
            val events = get<RampEventsService>()
            ScheduledJob("ramp.sweep-verifications", VERIFICATIONS_INTERVAL) { events.sweepVerifications() }
        }
        single(named("ramp.announce-verifications")) {
            val events = get<RampEventsService>()
            ScheduledJob(
                "ramp.announce-verifications",
                ANNOUNCE_VERIFICATIONS_INTERVAL,
            ) { events.announceVerifications() }
        }
        single(named("ramp.prune-routing")) {
            val engine = get<RampEngineService>()
            ScheduledJob("ramp.prune-routing", PRUNE_ROUTING_INTERVAL) { engine.pruneRoutingLog() }
        }
        // Merchant emails (2026-11-24): the alerts due, and the daily summaries.
        single(named("ramp.merchant-alerts")) {
            val security = get<RampSecurityService>()
            ScheduledJob("ramp.merchant-alerts", ALERTS_INTERVAL) { security.sendAlerts() }
        }
        single(named("ramp.daily-summaries")) {
            val security = get<RampSecurityService>()
            ScheduledJob("ramp.daily-summaries", DAILY_SUMMARIES_INTERVAL) { security.dailySummaries() }
        }
        single(named("ramp.purge-expired")) {
            val expiry = RampExpiry(get(named("ramp.database")))
            ScheduledJob("ramp.purge-expired", PURGE_INTERVAL) { expiry.run() }
        }

        // the ops process's jobs: only it holds the secret that signs for the ramp's wallets
        single(named("ramp.release")) {
            val jobs = get<RampOpsJobsService>()
            OpsJob("ramp.release", RELEASE_INTERVAL) { onEachNetwork { jobs.release(it) } }
        }
        single(named("ramp.settle-fees")) {
            val jobs = get<RampOpsJobsService>()
            OpsJob("ramp.settle-fees", SETTLE_INTERVAL) { onEachNetwork { jobs.settle(it) } }
        }
    }

/**
 * The line that says what happened to the merchants' sessions across a restart, for checking a deploy took nobody
 * offline: counts only, never a merchant's keys.
 */
private fun logSessions(tally: SessionTally) {
    LoggerFactory
        .getLogger("com.circaso.ramp.sessions")
        .info(
            "ramp online sessions restored: {}, ended: {} (missing copy: {}, unreadable copy: {})",
            tally.restored,
            tally.ended,
            tally.missing,
            tally.unreadable,
        )
}

private fun Scope.treasury(): TreasuryCustody? =
    getOrNull<TreasuryCustody>() ?: getOrNull<TreasuryCustody>(named(DEV_TREASURY))

/** A payment partner's own identity check (2027-01-01): R11, and the two contracts payments looks up. */
private fun Module.partnerKyc(clock: Clock) {
    single { PersonKeys(get(), get(), get(), get(), get()) }
    single<PersonClearanceRepository> { PersonClearanceRepositoryImpl(get(named("ramp.database"))) }
    single { PersonHolds(get(), get(), get(), get(), get(), get(), get(), clock) }
    single { GetPersonHold(get()) }
    single { ClearPersonHold(get()) }
    single { PartnerKycStandings(get(), get(), get(), get(), get(), get(), get(), clock) }
    single {
        val koin = this
        GetPartnerKyc { koin.getOrNull<PartnerKycScreen>() }
    }
    single {
        val koin = this
        AgreeToPartnerKyc { koin.getOrNull<PartnerKycScreen>() }
    }
    single {
        val koin = this
        OpenPartnerKycPage { koin.getOrNull<PartnerKycScreen>() }
    }
    single { GetKnownPartnerKycStanding(get()) }
    single { ConfirmPartnerKycStanding(get()) }
    single { TellPartnerKycMoved(get()) }
    single { PartnerKycService(get(), get(), get(), get(), get(), get()) }
    single<PartnerKycPolicy> { PartnerKycPolicyImpl(get()) }
    single<PartnerKycListener> { PartnerKycListenerImpl(get()) }
}
