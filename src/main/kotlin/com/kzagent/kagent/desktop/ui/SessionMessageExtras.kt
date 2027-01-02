package com.kzagent.kagent.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.SubcomposeAsyncImage
import com.kzagent.kagent.desktop.ui.ImagePreviewState
import com.kzagent.kagent.desktop.ui.toPreviewItem
import com.kzagent.kagent.llm.ImageAttachment
import com.kzagent.kagent.llm.UrlCitation
import com.kzagent.kagent.llm.WebSearchUsage
import io.github.composefluent.FluentTheme
import io.github.composefluent.background.Layer
import io.github.composefluent.component.Text as FluentText
import java.awt.Desktop

@Composable
internal fun WebSearchCitationsSection(
    annotations: List<UrlCitation>,
    webSearchUsage: WebSearchUsage?,
) {
    val usageSummary = formatWebSearchUsageSummary(webSearchUsage)
    Layer(
        modifier = Modifier.fillMaxWidth(),
        shape = FluentTheme.shapes.control,
        color = FluentTheme.colors.background.layer.alt,
        border = BorderStroke(1.dp, FluentTheme.colors.stroke.card.default),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (annotations.isNotEmpty()) {
                    FluentText(
                        text = "参考来源（${annotations.size}）",
                        style = FluentTheme.typography.bodyStrong,
                        color = FluentTheme.colors.text.text.primary,
                    )
                } else {
                    Spacer(Modifier.width(1.dp))
                }
                if (usageSummary != null) {
                    FluentText(
                        text = usageSummary,
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                    )
                }
            }
            annotations.forEachIndexed { index, citation ->
                val safeUri = remember(citation.url) { parseSafeCitationUri(citation.url) }
                val meta = listOfNotNull(
                    citation.siteName?.takeIf(String::isNotBlank),
                    citation.publishTime?.takeIf(String::isNotBlank),
                ).joinToString(" · ")
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { mod ->
                            if (safeUri != null) {
                                mod.clickable {
                                    runCatching {
                                        if (
                                            Desktop.isDesktopSupported() &&
                                            Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
                                        ) {
                                            Desktop.getDesktop().browse(safeUri)
                                        }
                                    }
                                }
                            } else {
                                mod
                            }
                        }
                        .padding(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        FluentText(
                            text = "[${index + 1}]",
                            style = FluentTheme.typography.caption,
                            color = FluentTheme.colors.fillAccent.default,
                        )
                        FluentText(
                            text = formatCitationDisplayTitle(citation),
                            style = FluentTheme.typography.body,
                            color = if (safeUri != null) {
                                FluentTheme.colors.fillAccent.default
                            } else {
                                FluentTheme.colors.text.text.primary
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (meta.isNotEmpty()) {
                        FluentText(
                            text = meta,
                            style = FluentTheme.typography.caption,
                            color = FluentTheme.colors.text.text.secondary,
                            modifier = Modifier.padding(start = 24.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FluentText(
                        text = citation.url,
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                        modifier = Modifier.padding(start = 24.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MessageImageGallery(
    images: List<ImageAttachment>,
    onPreviewImage: (ImagePreviewState) -> Unit,
) {
    val previewItems = remember(images) { images.map { it.toPreviewItem() } }
    val cardShape = RoundedCornerShape(8.dp)
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        images.forEachIndexed { index, attachment ->
            val previewItem = previewItems[index]
            Column(
                modifier = Modifier
                    .width(152.dp)
                    .clip(cardShape)
                    .background(FluentTheme.colors.background.card.default, cardShape)
                    .border(1.dp, FluentTheme.colors.stroke.card.default, cardShape)
                    .clickable {
                        onPreviewImage(ImagePreviewState(items = previewItems, initialIndex = index))
                    }
                    .padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(104.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(FluentTheme.colors.background.layer.alt),
                    contentAlignment = Alignment.Center,
                ) {
                    SubcomposeAsyncImage(
                        model = previewItem.model,
                        contentDescription = previewItem.title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        loading = {
                            FluentText(
                                "加载中…",
                                style = FluentTheme.typography.caption,
                                color = FluentTheme.colors.text.text.secondary,
                            )
                        },
                        error = {
                            FluentText(
                                "图片不可用",
                                style = FluentTheme.typography.caption,
                                color = FluentTheme.colors.system.critical,
                            )
                        },
                    )
                }
                FluentText(
                    text = previewItem.title,
                    style = FluentTheme.typography.caption,
                    color = FluentTheme.colors.text.text.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
