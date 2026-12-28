package ru.citeck.ecos.model.domain.contentcheckout.service

import org.springframework.stereotype.Component
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef
import java.time.Instant

@Component
class ContentCheckoutService(
    private val recordsService: RecordsService
) {

    enum class Mode {
        MANUAL,
        EDITOR
    }

    companion object {
        private const val ASPECT_ID = "content-checkout"

        private const val ATT_IS_CHECKED_OUT = "checkout:isCheckedOut?bool"
        private const val ATT_CHECKED_OUT_BY = "checkout:checkedOutBy?localId"
        private const val ATT_CHECKED_OUT_MODE = "checkout:checkedOutMode?str"

        private fun parseMode(value: String): Mode? {
            return Mode.entries.firstOrNull { it.name == value }
        }
    }

    @JvmOverloads
    fun checkout(
        ref: EntityRef,
        mode: Mode = Mode.MANUAL,
        contentAtt: String = RecordConstants.ATT_CONTENT
    ) {
        validateContentWritePermission(ref, contentAtt)
        val state = getCheckoutStateAsSystem(ref)
        val currentUser = AuthContext.getCurrentUser()

        if (state.isCheckedOut) {
            if (mode == Mode.EDITOR && state.checkedOutMode == Mode.EDITOR) {
                return
            }
            if (currentUser.isNotBlank() && state.checkedOutBy == currentUser && state.checkedOutMode == mode) {
                return
            }
            val lockedBy = if (state.checkedOutMode == Mode.EDITOR) {
                "document editor"
            } else {
                "'${state.checkedOutBy}'"
            }
            error("Document content is already checked out by $lockedBy")
        }

        AuthContext.runAsSystem {
            recordsService.mutate(
                ref,
                mapOf(
                    "att_add__aspects" to ASPECT_ID,
                    "checkout:isCheckedOut" to true,
                    "checkout:checkedOutBy" to EntityRef.create(AppName.EMODEL, "person", currentUser),
                    "checkout:checkedOutTime" to Instant.now(),
                    "checkout:checkedOutMode" to mode.name
                )
            )
        }
    }

    @JvmOverloads
    fun cancelCheckout(
        ref: EntityRef,
        contentAtt: String = RecordConstants.ATT_CONTENT
    ) {
        if (ref.isEmpty()) {
            error("Permission denied: current user cannot modify content of this document")
        }
        val isSystemOrAdmin = AuthContext.isRunAsSystemOrAdmin()
        if (!isSystemOrAdmin) {
            validateContentWritePermission(ref, contentAtt)
        }
        val state = getCheckoutStateAsSystem(ref)
        if (!state.isCheckedOut) {
            return
        }
        if (!isSystemOrAdmin && state.checkedOutMode != Mode.EDITOR) {
            val currentUser = AuthContext.getCurrentUser()
            if (currentUser.isBlank() || state.checkedOutBy != currentUser) {
                error(
                    "Only the user who checked out the document content ('${state.checkedOutBy}') " +
                        "or an admin can perform this action"
                )
            }
        }
        removeCheckoutAspect(ref)
    }

    @JvmOverloads
    fun checkin(
        ref: EntityRef,
        content: EntityRef,
        comment: String = "",
        majorVersion: Boolean = false,
        contentAtt: String = RecordConstants.ATT_CONTENT
    ) {
        val effectiveContentAtt = contentAtt.ifBlank { RecordConstants.ATT_CONTENT }
        validateContentWritePermission(ref, effectiveContentAtt)
        val state = getCheckoutStateAsSystem(ref)
        if (!state.isCheckedOut) {
            error("Document is not checked out. Checkin is not allowed.")
        }
        if (!AuthContext.isRunAsSystem() && state.checkedOutMode != Mode.EDITOR) {
            val currentUser = AuthContext.getCurrentUser()
            if (currentUser.isBlank() || state.checkedOutBy != currentUser) {
                error("Only the user who checked out the document content ('${state.checkedOutBy}') can check in")
            }
        }
        validateContentReadPermission(content)
        val versionDiff = if (majorVersion) "+1.0" else "+0.1"
        AuthContext.runAsSystem {
            recordsService.mutate(
                ref,
                mapOf(
                    "version:version" to versionDiff,
                    "version:comment" to comment,
                    effectiveContentAtt to content
                )
            )
        }
        removeCheckoutAspect(ref)
    }

    data class CheckoutState(
        val isCheckedOut: Boolean,
        val checkedOutBy: String,
        val checkedOutMode: Mode?
    )

    fun getCheckoutState(ref: EntityRef): CheckoutState {
        if (ref.isEmpty()) {
            return CheckoutState(
                isCheckedOut = false,
                checkedOutBy = "",
                checkedOutMode = null
            )
        }
        return readCheckoutState(ref)
    }

    fun isCheckedOut(ref: EntityRef): Boolean {
        return getCheckoutState(ref).isCheckedOut
    }

    fun getCheckedOutBy(ref: EntityRef): String {
        return getCheckoutState(ref).checkedOutBy
    }

    fun getCheckedOutMode(ref: EntityRef): Mode? {
        return getCheckoutState(ref).checkedOutMode
    }

    private fun getCheckoutStateAsSystem(ref: EntityRef): CheckoutState {
        return AuthContext.runAsSystem {
            readCheckoutState(ref)
        }
    }

    private fun readCheckoutState(ref: EntityRef): CheckoutState {
        val atts = recordsService.getAtts(
            ref,
            mapOf(
                "isCheckedOut" to ATT_IS_CHECKED_OUT,
                "checkedOutBy" to ATT_CHECKED_OUT_BY,
                "checkedOutMode" to ATT_CHECKED_OUT_MODE
            )
        ).getAtts()
        return CheckoutState(
            isCheckedOut = atts["isCheckedOut"].asBoolean(),
            checkedOutBy = atts["checkedOutBy"].asText(),
            checkedOutMode = parseMode(atts["checkedOutMode"].asText())
        )
    }

    private fun removeCheckoutAspect(ref: EntityRef) {
        AuthContext.runAsSystem {
            recordsService.mutate(
                ref,
                mapOf(
                    "att_rem__aspects" to ASPECT_ID,
                    "checkout:isCheckedOut" to false,
                    "checkout:checkedOutBy" to "",
                    "checkout:checkedOutTime" to null,
                    "checkout:checkedOutMode" to ""
                )
            )
        }
    }

    private fun validateContentWritePermission(
        ref: EntityRef,
        contentAtt: String = RecordConstants.ATT_CONTENT
    ) {
        if (ref.isEmpty()) {
            error("Permission denied: current user cannot modify content of this document")
        }
        if (AuthContext.isRunAsSystem()) {
            return
        }
        val effectiveContentAtt = contentAtt.ifBlank { RecordConstants.ATT_CONTENT }
        val perms = recordsService.getAtts(
            ref,
            mapOf(
                "notExists" to "${RecordConstants.ATT_NOT_EXISTS}?bool!false",
                "hasWrite" to "permissions._has.Write?bool!false",
                "isContentProtected" to "${RecordConstants.ATT_EDGE}.$effectiveContentAtt.protected?bool!"
            )
        ).getAtts()
        if (perms["notExists"].asBoolean() || !perms["hasWrite"].asBoolean() || perms["isContentProtected"].asBoolean()) {
            error("Permission denied: current user cannot modify content of this document")
        }
    }

    private fun validateContentReadPermission(contentRef: EntityRef) {
        if (contentRef.isEmpty()) {
            error("Permission denied: current user cannot read source content")
        }
        if (AuthContext.isRunAsSystem()) {
            return
        }
        val perms = recordsService.getAtts(
            contentRef,
            mapOf(
                "notExists" to "${RecordConstants.ATT_NOT_EXISTS}?bool!false",
                "hasRead" to "permissions._has.Read?bool!false",
                "isContentUnreadable" to "${RecordConstants.ATT_EDGE}.${RecordConstants.ATT_CONTENT}.unreadable?bool!"
            )
        ).getAtts()
        if (perms["notExists"].asBoolean() || !perms["hasRead"].asBoolean() || perms["isContentUnreadable"].asBoolean()) {
            error("Permission denied: current user cannot read source content")
        }
    }
}
