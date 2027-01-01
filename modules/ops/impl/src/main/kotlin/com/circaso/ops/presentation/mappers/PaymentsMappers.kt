package com.circaso.ops.presentation.mappers

import com.circaso.ops.presentation.dto.OfferedPartnerDto
import com.circaso.ops.presentation.dto.PartnerCheckResponse
import com.circaso.ops.presentation.dto.PartnerKycStandingDto
import com.circaso.ops.presentation.dto.PartnerKycStandingsResponse
import com.circaso.ops.presentation.dto.PartnerLimitsDto
import com.circaso.ops.presentation.dto.PartnerRouteDto
import com.circaso.ops.presentation.dto.PaymentPreviewDto
import com.circaso.ops.presentation.dto.PaymentPreviewResponse
import com.circaso.ops.presentation.dto.PaymentSettingsResponse
import com.circaso.ops.presentation.dto.TopUpCheckDto
import com.circaso.ops.presentation.dto.TopUpLimitsDto
import com.circaso.ops.presentation.dto.TopUpRouteDto
import com.circaso.ops.presentation.dto.UpdatePaymentSettingsRequest
import com.circaso.payments.api.OpsPartnerCheck
import com.circaso.payments.api.OpsPartnerKyc
import com.circaso.payments.api.OpsPartnerLimits
import com.circaso.payments.api.OpsPartnerRoute
import com.circaso.payments.api.OpsPaymentPreviewAccess
import com.circaso.payments.api.OpsPaymentSettings
import com.circaso.payments.api.OpsPaymentSettingsUpdate
import com.circaso.payments.api.OpsTopUpRoute
import com.circaso.payments.api.TopUpLimitsView
import com.circaso.shared.Network
import com.circaso.shared.UserId

fun UpdatePaymentSettingsRequest.toUpdate(network: Network) =
    OpsPaymentSettingsUpdate(
        network = network,
        offRampState = offRampState.trim().uppercase(),
        offRampPartners = offRampPartners.map { it.trim() },
        version = version,
        ordersAllowed = ordersAllowed,
        onRampState = onRampState?.trim()?.uppercase(),
        onRampPartners = onRampPartners?.map { it.trim() },
        onRampOrdersAllowed = onRampOrdersAllowed,
    )

fun OpsPaymentSettings.toResponse() =
    PaymentSettingsResponse(
        network = network.name,
        offRampState = offRampState,
        offRampPartners = offRampPartners,
        ordersAllowed = ordersAllowed,
        offered = offered.map { OfferedPartnerDto(it.name, it.isAvailable) },
        version = version,
        updatedBy = updatedBy,
        updatedAt = updatedAt.toString(),
        onRampState = onRampState,
        onRampPartners = onRampPartners,
        onRampOrdersAllowed = onRampOrdersAllowed,
    )

fun List<OpsPaymentPreviewAccess>.toPaymentPreview(network: Network) =
    PaymentPreviewResponse(
        network.name,
        map { PaymentPreviewDto(it.userId.toString(), it.grantedBy, it.at.toString()) },
    )

fun OpsPartnerCheck.toResponse() =
    PartnerCheckResponse(
        name = name,
        network = network.name,
        available = isAvailable,
        problem = problem,
        routes = routes.map { it.toDto() },
        topUps = topUps?.let { TopUpCheckDto(it.problem, it.oneTimeCode, it.routes.map { way -> way.toDto() }) },
    )

private fun OpsTopUpRoute.toDto() =
    TopUpRouteDto(
        blockchain = route.blockchain,
        asset = route.asset,
        kind = route.kind,
        countryIso = route.countryIso,
        currency = route.currency,
        operator = route.operator,
        carrier = route.carrier,
        tokenAddress = route.tokenAddress,
        contract = route.contract,
        closed = route.closed,
        limits = limits?.toDto(),
        problem = route.problem,
    )

private fun TopUpLimitsView.toDto() =
    TopUpLimitsDto(
        payMinMinor = payMin.amountMinor.toString(),
        payMaxMinor = payMax.amountMinor.toString(),
        payStepMinor = payStep?.amountMinor?.toString(),
        receiveMinMinor = receiveMin.amountMinor.toString(),
        receiveMaxMinor = receiveMax.amountMinor.toString(),
    )

fun List<OpsPartnerKyc>.toStandings(userId: UserId, network: Network) =
    PartnerKycStandingsResponse(
        userId = userId.toString(),
        network = network.name,
        partners =
            map {
                PartnerKycStandingDto(
                    partner = it.partner,
                    state = it.state,
                    agreedAt = it.agreedAt.toString(),
                    consentVersion = it.consentVersion,
                    checkedAt = it.checkedAt.toString(),
                    passedAt = it.passedAt?.toString(),
                )
            },
    )

private fun OpsPartnerRoute.toDto() =
    PartnerRouteDto(
        blockchain = blockchain,
        asset = asset,
        kind = kind,
        countryIso = countryIso,
        currency = currency,
        operator = operator,
        carrier = carrier,
        tokenAddress = tokenAddress,
        contract = contract,
        closed = closed,
        limits = limits?.toDto(),
        problem = problem,
    )

private fun OpsPartnerLimits.toDto() =
    PartnerLimitsDto(
        payMinMinor = payMin.amountMinor.toString(),
        payMaxMinor = payMax.amountMinor.toString(),
        receiveMinMinor = receiveMin.amountMinor.toString(),
        receiveMaxMinor = receiveMax.amountMinor.toString(),
        receiveStepMinor = receiveStep?.amountMinor?.toString(),
    )
