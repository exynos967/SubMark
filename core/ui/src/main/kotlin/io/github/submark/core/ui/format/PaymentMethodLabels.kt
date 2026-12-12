package io.github.submark.core.ui.format

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.submark.core.model.PaymentMethod
import io.github.submark.core.model.SystemPaymentMethods
import io.github.submark.core.ui.R

/** Preset payment methods are stored with English names; show them localized. */
fun PaymentMethod.presetNameRes(): Int? = when (id) {
    SystemPaymentMethods.NONE -> R.string.ui_pm_none
    SystemPaymentMethods.ALIPAY -> R.string.ui_pm_alipay
    SystemPaymentMethods.APPLE_PAY -> R.string.ui_pm_apple_pay
    SystemPaymentMethods.BANK_CARD -> R.string.ui_pm_bank_card
    SystemPaymentMethods.CASH -> R.string.ui_pm_cash
    SystemPaymentMethods.CREDIT_CARD -> R.string.ui_pm_credit_card
    SystemPaymentMethods.GOOGLE_PAY -> R.string.ui_pm_google_pay
    SystemPaymentMethods.PAYPAL -> R.string.ui_pm_paypal
    SystemPaymentMethods.WECHAT_PAY -> R.string.ui_pm_wechat_pay
    else -> null
}

@Composable
fun PaymentMethod.localizedName(): String = presetNameRes()?.let { stringResource(it) } ?: name
