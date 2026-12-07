package ru.citeck.ecos.model.domain.workspace.listener

import org.springframework.stereotype.Component
import ru.citeck.ecos.data.sql.records.listener.DbRecordDeletedEvent
import ru.citeck.ecos.data.sql.records.listener.DbRecordsListenerAdapter

@Component
class WikiRootProtectionListener : DbRecordsListenerAdapter() {

    companion object {
        const val WIKI_ROOT_SUFFIX = "\$ROOT"
    }

    override fun onDeleted(event: DbRecordDeletedEvent) {
        val localId = event.globalRef.getLocalId()
        if (localId.endsWith(WIKI_ROOT_SUFFIX)) {
            throw IllegalStateException("Permission denied to delete wiki root '${event.globalRef}'")
        }
    }
}
