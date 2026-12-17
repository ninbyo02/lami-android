package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.spaces.SPACE_IMAGE_LIMIT
import io.github.ninbyo02.lami.spaces.SpaceImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SpaceComposerImages(
    workspace: SpaceWorkspace,
    draft: SpaceDraft,
    canEdit: Boolean,
    onPickImages: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = onPickImages,
            enabled = canEdit && workspace.canPickImages,
            modifier = Modifier.testTag("space-add-images"),
        ) {
            Icon(Icons.Outlined.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                stringResource(if (workspace.importingImages) R.string.space_image_importing else R.string.space_add_images),
                Modifier.padding(start = 6.dp),
            )
        }
        if (draft.images.isNotEmpty()) {
            Text(
                stringResource(R.string.space_image_count, draft.images.size, SPACE_IMAGE_LIMIT),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (draft.images.isNotEmpty()) {
        val inherited = draft.inheritedImages.map(SpaceImage::id).toSet()
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(draft.images, key = { _, image -> image.id }) { index, image ->
                val label = stringResource(R.string.space_image_label, index + 1)
                SpaceImageChip(
                    image,
                    label = label,
                    removeLabel = stringResource(
                        if (image.id in inherited) R.string.space_remove_saved_image else R.string.space_remove_image,
                        label,
                    ),
                    enabled = canEdit && workspace.draftReady,
                    onRemove = { scope.launch { workspace.removeImage(image.id) } },
                )
            }
        }
    }
    val error = if (workspace.imageLimitExceeded) {
        stringResource(R.string.space_image_limit, SPACE_IMAGE_LIMIT)
    } else workspace.imageError
    if (error != null) {
        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SpaceImageChip(image: SpaceImage, label: String, removeLabel: String, enabled: Boolean, onRemove: () -> Unit) {
    val thumbnail by produceState<ImageBitmap?>(null, image.file) {
        value = withContext(Dispatchers.IO) {
            val options = BitmapFactory.Options().apply { inSampleSize = 8 }
            BitmapFactory.decodeFile(image.file.path, options)?.asImageBitmap()
        }
    }
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(
            modifier = Modifier.padding(start = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.padding(vertical = 5.dp).size(34.dp).clip(MaterialTheme.shapes.extraSmall)) {
                thumbnail?.let {
                    Image(it, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                }
            }
            Text(label, style = MaterialTheme.typography.labelMedium)
            IconButton(onClick = onRemove, enabled = enabled, modifier = Modifier.testTag("space-remove-image-${image.id}")) {
                Icon(Icons.Outlined.Close, removeLabel)
            }
        }
    }
}
