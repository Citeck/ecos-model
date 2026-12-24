package ru.citeck.ecos.model.domain.doceditor.onlyoffice

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import ru.citeck.ecos.commons.data.DataValue
import ru.citeck.ecos.commons.json.Json
import ru.citeck.ecos.records2.predicate.element.elematts.RecordAttsElement
import ru.citeck.ecos.records2.predicate.model.Predicate
import ru.citeck.ecos.records3.RecordsServiceFactory
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts

class OnlyOfficeActionTest {

    @Test
    fun pdfEditingRequiresWriteAccessAndAllowsEditorCheckoutOnly() {
        val resource = requireNotNull(javaClass.getResource("/eapps/artifacts/ui/action/edit-in-onlyoffice-tfm.json"))
        val action = DataValue.create(resource.readText())
        val predicate = Json.mapper.convertNotNull(action["evaluator"]["config"]["predicate"], Predicate::class.java)
        val predicates = RecordsServiceFactory().predicateService
        val file = RecordAtts("emodel/file@test").apply {
            setAtt("?id", getId().toString())
            setAtt("_content.mimeType?str", "application/pdf")
            setAtt("permissions._has.Write?bool", true)
            setAtt("checkout:isCheckedOut?bool!", false)
        }

        fun canEdit() = predicates.isMatch(RecordAttsElement.create(file), predicate)

        assertThat(canEdit()).isTrue()
        file.setAtt("permissions._has.Write?bool", false)
        assertThat(canEdit()).isFalse()
        file.setAtt("permissions._has.Write?bool", true)
        file.setAtt("checkout:isCheckedOut?bool!", true)
        file.setAtt("checkout:checkedOutMode?str", "MANUAL")
        assertThat(canEdit()).isFalse()
        file.setAtt("checkout:checkedOutMode?str", "EDITOR")
        assertThat(canEdit()).isTrue()
    }
}
