package uk.yurin.kons.shell.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.painterResource
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.kons_logo_dark
import uk.yurin.kons.resources.kons_logo_light
import uk.yurin.kons.resources.kons_symbol_dark
import uk.yurin.kons.resources.kons_symbol_light
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.keyboardScrollable

private data class CreditNotice(
    val name: String,
    val detail: String,
    val license: String,
)

private val ThirdPartyCredits = listOf(
    CreditNotice(
        name = "wlroots",
        detail = "0.21 · Modular Wayland compositor library (privately built)",
        license = "MIT",
    ),
    CreditNotice(
        name = "Skiko",
        detail = "JetBrains Skia bindings for Kotlin (local EGL/GLES wlroots renderer backend)",
        license = "Apache-2.0",
    ),
    CreditNotice(
        name = "Fcitx5 for Android & fcitx5 / libime",
        detail = "eb5b5021 · fcitx5 5.1.22, libime 1.1.16, fcitx5-chinese-addons 5.1.14",
        license = "LGPL-2.1-or-later",
    ),
    CreditNotice(
        name = "OpenCC",
        detail = "Open Chinese Convert dictionaries bundled for Pinyin addons",
        license = "Apache-2.0",
    ),
    CreditNotice(
        name = "Metrolist & YouLyPlus",
        detail = "commit 3bc55d65 · Word-synced lyrics UI and timing model",
        license = "GPL-3.0 / MIT",
    ),
    CreditNotice(
        name = "Ktor",
        detail = "3.6.1 · Asynchronous HTTP client",
        license = "Apache-2.0",
    ),
    CreditNotice(
        name = "Material Symbols & MaterialKolor",
        detail = "Vector iconography and dynamic Material You color schemes",
        license = "Apache-2.0 / MIT",
    ),
)

/**
 * Branded hero banner rendering the adaptive light/dark Kons wordmark from
 * `kons-logo-kit` alongside stack identity chips.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KonsHeroCard(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val logo = if (dark) Res.drawable.kons_logo_dark else Res.drawable.kons_logo_light

    Surface(
        shape = MaterialTheme.shapes.largeIncreased,
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        modifier = modifier.fillMaxWidth().testTag("kons-hero-card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Image(
                painter = painterResource(logo),
                contentDescription = "Kons logo",
                contentScale = ContentScale.Fit,
                alignment = Alignment.CenterStart,
                modifier = Modifier.height(48.dp),
            )
            Text(
                text = "Wayland compositor shell powered by Compose, wlroots, and Skiko.",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HeroChip("wlroots 0.21")
                HeroChip("Compose")
                HeroChip("Skiko GLES")
                HeroChip("JDK 27 FFM")
            }
        }
    }
}

@Composable
private fun HeroChip(label: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = scheme.secondaryContainer,
        contentColor = scheme.onSecondaryContainer,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

/**
 * Credits and project information sub-screen describing the Cons mark identity,
 * core compositor layers, and third-party notices from `THIRD_PARTY_NOTICES`.
 */
@Composable
internal fun SettingsCreditsScreen(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val symbol = if (dark) Res.drawable.kons_symbol_dark else Res.drawable.kons_symbol_light
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    Column(
        modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .testTag("settings-credits-screen")
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        KonsHeroCard()

        SectionTitle("Cons mark")
        SettingsCardGroup {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(symbol),
                    contentDescription = "Kons symbol",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(44.dp),
                )
                Box(Modifier.weight(1f)) {
                    Text(
                        text = "A curved Lisp parenthesis, two branching arms, and a violet cons dot make a compact K — binding Wayland and Compose into one pair.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }

        SectionTitle("Third-party open source")
        SettingsCardGroup {
            Column(Modifier.fillMaxWidth()) {
                ThirdPartyCredits.forEachIndexed { index, notice ->
                    if (index > 0) {
                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.35f))
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = notice.name,
                                style = MaterialTheme.typography.titleSmall,
                                color = scheme.onSurface,
                            )
                            Text(
                                text = notice.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = scheme.surfaceContainerHighest,
                            contentColor = scheme.onSurfaceVariant,
                        ) {
                            Text(
                                text = notice.license,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
