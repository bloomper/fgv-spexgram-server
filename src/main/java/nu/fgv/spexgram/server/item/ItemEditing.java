/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */


package nu.fgv.spexgram.server.item;

import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.immich.ImmichClient;
import nu.fgv.spexgram.server.immich.ImmichRejectedException;
import nu.fgv.spexgram.server.item.ItemDtos.ItemDto;
import nu.fgv.spexgram.server.item.ItemDtos.PhotoEditDto;
import nu.fgv.spexgram.server.media.MediaSigner;
import nu.fgv.spexgram.server.util.StoredText;
import nu.fgv.spexgram.server.util.error.BadRequestException;
import nu.fgv.spexgram.server.util.error.ResourceNotFoundException;
import nu.fgv.spexgram.server.visibility.Viewer;
import nu.fgv.spexgram.server.visibility.ViewerService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Editing photos for editors: turning, mirroring and cropping them. Immich keeps the edits and the original file as
 * it was, and makes the edited thumbnails and preview in its {@code editor} queue; {@link ItemProcessing} notices when
 * it is done and gives the item new media addresses ({@link Item#getEditRevision()}). Until then the old ones are shown.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class ItemEditing {

    private final ItemRepository repository;
    private final ImmichClient immichClient;
    private final ViewerService viewerService;
    private final ItemViews views;
    private final MediaSigner signer;
    private final AuditService auditService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    public ItemEditing(final ItemRepository repository, final ImmichClient immichClient, final ViewerService viewerService,
                       final ItemViews views, final MediaSigner signer, final AuditService auditService,
                       final TransactionTemplate transactionTemplate, final Clock clock) {
        this.repository = repository;
        this.immichClient = immichClient;
        this.viewerService = viewerService;
        this.views = views;
        this.signer = signer;
        this.auditService = auditService;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * The photo's edits and its unedited preview, for editing it again.
     */
    public PhotoEditDto photoEdit(final UUID id) {
        viewerService.current().requireEditor();

        final UUID asset = editableAsset(id);
        final ImmichClient.Size size = sourceSize(asset);
        final PhotoEdit edit = PhotoEdit.fromImmich(immichClient.edits(asset), size);
        final Instant expires = signer.expiry();

        return new PhotoEditDto(edit.rotation(), edit.mirrored(), edit.crop(),
                signer.sign(asset, MediaSigner.Variant.SOURCE, expires), size.width(), size.height(), expires);
    }

    /**
     * Replaces the photo's edits; none undoes them.
     *
     * @throws BadRequestException for a video, a photo Immich has not finished with, or one Immich does not edit
     */
    public ItemDto edit(final UUID id, final PhotoEdit input) {
        final Viewer viewer = viewerService.current();

        viewer.requireEditor();

        final PhotoEdit edit = input.normalized();
        final UUID asset = editableAsset(id);

        try {
            immichClient.edit(asset, edit.isNone() ? List.of() : edit.toImmich(sourceSize(asset)));
        } catch (final ImmichRejectedException e) {
            throw new BadRequestException("error.item.editRejected", e.getMessage());
        }
        return Objects.requireNonNull(transactionTemplate.execute(_ -> {
            final Item item = repository.findByUuid(id).orElseThrow(() -> new ResourceNotFoundException(Item.class, id));

            item.setEditPendingSince(clock.instant());
            auditService.record("EDIT", "ITEM", item.getUuid(),
                    StoredText.of(edit.isNone() ? "audit.item.editUndo" : "audit.item.edit", ItemService.describe(item)));
            return views.toDto(item, viewer);
        }));
    }

    private UUID editableAsset(final UUID id) {
        final Item item = repository.findByUuid(id).orElseThrow(() -> new ResourceNotFoundException(Item.class, id));

        if (item.getType() != ItemType.PHOTO || item.getStatus() != ItemStatus.READY || item.getImmichAssetId() == null) {
            throw new BadRequestException("error.item.notEditable");
        }
        return item.getImmichAssetId();
    }

    private ImmichClient.Size sourceSize(final UUID asset) {
        return immichClient.sourceSize(asset).orElseThrow(() -> new BadRequestException("error.item.notEditable"));
    }
}
