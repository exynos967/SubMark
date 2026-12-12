package io.github.submark.core.ui.component

import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.submark.core.domain.BillingCalculator
import io.github.submark.core.model.BundleRole
import io.github.submark.core.model.IconType
import io.github.submark.core.model.RenewalType
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import io.github.submark.core.ui.R
import io.github.submark.core.ui.format.BadgeTone
import io.github.submark.core.ui.icon.SubscriptionIcon
import io.github.submark.core.ui.theme.LocalThemeConfig
import io.github.submark.core.ui.theme.SubMarkTheme
import io.github.submark.core.ui.theme.ThemeConfig
import java.time.LocalDate

enum class SubscriptionBadge(@StringRes val labelRes: Int, val tone: BadgeTone) {
    OVERDUE(R.string.ui_badge_overdue, BadgeTone.ERROR),
    PAUSED(R.string.ui_badge_paused, BadgeTone.NEUTRAL),
    TRIAL(R.string.ui_badge_trial, BadgeTone.TERTIARY),
    SHARED(R.string.ui_badge_shared, BadgeTone.SECONDARY),
    SINGLE_CYCLE(R.string.ui_badge_single_cycle, BadgeTone.NEUTRAL),
    CHILD(R.string.ui_badge_child, BadgeTone.SECONDARY),
    LIFETIME(R.string.ui_badge_lifetime, BadgeTone.SUCCESS),
    WISHLIST(R.string.ui_badge_wishlist, BadgeTone.TERTIARY),
    AUTO(R.string.ui_badge_auto, BadgeTone.NEUTRAL),

    ;

    companion object {
        /** Badges derived from a subscription, most important first. AUTO is opt-in because it applies to most rows. */
        fun of(sub: Subscription, today: LocalDate, includeAuto: Boolean = false): List<SubscriptionBadge> = buildList {
            if (BillingCalculator.isOverdue(sub, today)) add(OVERDUE)
            if (sub.status == SubscriptionStatus.PAUSED) add(PAUSED)
            if (sub.renewalType == RenewalType.TRIAL) add(TRIAL)
            if (sub.isShared) add(SHARED)
            if (sub.isSingleCycle) add(SINGLE_CYCLE)
            if (sub.bundleRole == BundleRole.CHILD) add(CHILD)
            if (sub.kind == SubscriptionKind.LIFETIME) add(LIFETIME)
            if (sub.kind == SubscriptionKind.WISHLIST) add(WISHLIST)
            if (includeAuto && sub.renewalType == RenewalType.AUTO && sub.kind != SubscriptionKind.LIFETIME) add(AUTO)
        }
    }
}

enum class SubscriptionCardVariant { LIST, GRID }

/**
 * Subscription row/tile built from plain display values (format them with [formatMoney],
 * [io.github.submark.core.ui.format.CycleLabels], [io.github.submark.core.ui.format.DateLabels]).
 *
 * @param priceText e.g. "$9.99"; the user's share for a shared subscription.
 * @param totalPriceText small line under the price, e.g. the full price of a shared subscription.
 * @param cycleText e.g. "/mo" or "Monthly".
 * @param dateText the single date line, e.g. "Next: Mar 14".
 * @param dueDate with [today], shows a [CountdownBadge].
 * @param accentColor category color; tints the card and its icon tile when colorful cards are on.
 * @param dimmed lowers emphasis (paused/archived rows).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SubscriptionCard(
    name: String,
    priceText: String,
    modifier: Modifier = Modifier,
    cycleText: String? = null,
    totalPriceText: String? = null,
    extraPrices: List<String> = emptyList(),
    dateText: String? = null,
    secondaryText: String? = null,
    iconType: IconType? = null,
    iconValue: String? = null,
    dueDate: LocalDate? = null,
    today: LocalDate? = null,
    badges: List<SubscriptionBadge> = emptyList(),
    accentColor: Color? = null,
    variant: SubscriptionCardVariant = SubscriptionCardVariant.LIST,
    dimmed: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    // Colorful cards take the category chips' tonal style: a light wash of the category color, never a dark slab.
    val accent = accentColor?.takeIf { LocalThemeConfig.current.colorfulCards }
    val container = accent?.copy(alpha = 0.10f)?.compositeOver(MaterialTheme.colorScheme.surfaceContainerLow)
        ?: MaterialTheme.colorScheme.surfaceContainerLow
    val tile = accent?.copy(alpha = 0.18f)?.compositeOver(container) ?: MaterialTheme.colorScheme.primaryContainer
    val tint = accent?.let { iconTint(it, tile, MaterialTheme.colorScheme.onSurface) }
        ?: MaterialTheme.colorScheme.onPrimaryContainer
    val clickModifier = if (onClick != null || onLongClick != null) {
        Modifier.combinedClickable(onClick = { onClick?.invoke() }, onLongClick = onLongClick)
    } else {
        Modifier
    }
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = MaterialTheme.colorScheme.onSurface),
    ) {
        Box(Modifier.then(clickModifier).alpha(if (dimmed) 0.6f else 1f)) {
            val icon = @Composable {
                SubscriptionIcon(
                    type = iconType,
                    value = iconValue,
                    fallbackName = name,
                    size = 44.dp,
                    background = tile,
                    tint = tint,
                )
            }
            val countdown = @Composable {
                if (dueDate != null && today != null) CountdownBadge(dueDate, today)
            }
            when (variant) {
                SubscriptionCardVariant.LIST -> ListLayout(name, priceText, cycleText, totalPriceText, extraPrices, dateText, secondaryText, badges, icon, countdown)
                SubscriptionCardVariant.GRID -> GridLayout(name, priceText, cycleText, totalPriceText, extraPrices, dateText, secondaryText, badges, icon, countdown)
            }
        }
    }
}

internal fun iconTint(accent: Color, tile: Color, onSurface: Color): Color {
    val background = tile.luminance()
    fun contrast(color: Color): Float {
        val foreground = color.compositeOver(tile).luminance()
        return (maxOf(background, foreground) + 0.05f) / (minOf(background, foreground) + 0.05f)
    }
    return when {
        contrast(accent) >= 3f -> accent
        contrast(onSurface) >= 3f -> onSurface
        contrast(Color.Black) > contrast(Color.White) -> Color.Black
        else -> Color.White
    }
}

@Composable
private fun ListLayout(
    name: String,
    priceText: String,
    cycleText: String?,
    totalPriceText: String?,
    extraPrices: List<String>,
    dateText: String?,
    secondaryText: String?,
    badges: List<SubscriptionBadge>,
    icon: @Composable () -> Unit,
    countdown: @Composable () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        icon()
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            SubtleLine(listOfNotNull(secondaryText, dateText).joinToString(" · "))
            BadgeRow(badges)
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(horizontalAlignment = Alignment.End) {
                PriceLine(priceText, cycleText)
                totalPriceText?.let { SubtleLine(it) }
                extraPrices.forEach { SubtleLine(it) }
            }
            countdown()
        }
    }
}

@Composable
private fun GridLayout(
    name: String,
    priceText: String,
    cycleText: String?,
    totalPriceText: String?,
    extraPrices: List<String>,
    dateText: String?,
    secondaryText: String?,
    badges: List<SubscriptionBadge>,
    icon: @Composable () -> Unit,
    countdown: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            icon()
            Spacer(Modifier.weight(1f))
            countdown()
        }
        Spacer(Modifier.width(4.dp))
        Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        PriceLine(priceText, cycleText)
        totalPriceText?.let { SubtleLine(it) }
        extraPrices.forEach { SubtleLine(it) }
        SubtleLine(listOfNotNull(secondaryText, dateText).joinToString(" · "))
        BadgeRow(badges)
    }
}

@Composable
private fun PriceLine(priceText: String, cycleText: String?) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(priceText, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
        if (!cycleText.isNullOrEmpty()) {
            Text(
                cycleText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.padding(start = 2.dp, bottom = 1.dp),
            )
        }
    }
}

@Composable
private fun SubtleLine(text: String) {
    if (text.isNotEmpty()) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}


@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BadgeRow(badges: List<SubscriptionBadge>) {
    if (badges.isEmpty()) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.padding(top = 2.dp),
    ) {
        badges.forEach { StatusBadge(stringResource(it.labelRes), tone = it.tone) }
    }
}

@Preview(showBackground = true)
@Composable
private fun SubscriptionCardPreview() {
    val today = LocalDate.of(2026, 3, 10)
    SubMarkTheme {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SubscriptionCard(
                name = "Stream Max",
                priceText = "$15.49",
                cycleText = "/mo",
                dateText = "Mar 12",
                secondaryText = "Video",
                iconType = IconType.SYMBOL,
                iconValue = "movie",
                dueDate = today.plusDays(2),
                today = today,
                badges = listOf(SubscriptionBadge.SHARED, SubscriptionBadge.TRIAL),
            )
            SubscriptionCard(
                name = "Cloud Drive",
                priceText = "¥21",
                cycleText = "/mo",
                dateText = "Mar 8",
                dueDate = today.minusDays(2),
                today = today,
                badges = listOf(SubscriptionBadge.OVERDUE),
                variant = SubscriptionCardVariant.GRID,
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SubscriptionCardColorfulPreview() {
    SubMarkTheme(ThemeConfig(colorfulCards = true, dynamicColor = false)) {
        SubscriptionCard(
            name = "Music Plus",
            priceText = "$9.99",
            cycleText = "/mo",
            dateText = "Mar 20",
            iconType = IconType.SYMBOL,
            iconValue = "music",
            accentColor = Color(0xFFD6409F),
        )
    }
}
