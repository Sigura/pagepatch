package com.pagepatch.core.xfa

import com.pagepatch.core.Goldens
import com.pagepatch.core.TestFonts
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.forms.readFields
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M14: the FormCalc scripts of the XFA fixtures run on the in-memory form and on saving. */
class XfaScriptsTest {
    private val total = "order[0].total[0]"
    private val age = "form1[0].page1[0].age[0]"
    private val address = "form1[0].page1[0].address[0]"

    private fun op(name: String, value: String) = EditOp.parse(Json.obj("type" to Json.Str("fillField"), "name" to Json.Str(name), "value" to Json.Str(value)))

    private fun fields(bytes: ByteArray) = readFields(loadPdf(xfaFormPdf(bytes)!!).doc).fields.associateBy { it.name }

    // The sum of the quantities in a file's XFA data, read from the data itself rather than from the form.
    private fun qtySum(bytes: ByteArray): Int {
        val data = loadXfaForm(loadPdf(bytes).doc)!!.doc.data
        fun qty(n: XfaNode): List<Int> = (if (n.name == "qty") listOf(n.dataValueText()!!.trim().toInt()) else emptyList()) + n.children.flatMap { qty(it) }
        return qty(data).sum()
    }

    private fun savedTotal(bytes: ByteArray): String {
        val data = loadXfaForm(loadPdf(bytes).doc)!!.doc.data
        return data.children.single { it.name == "order" }.child("total")!!.dataValueText()!!
    }

    @Test fun theTotalShowsTheSumOfTheRowsAndCantBeTyped() {
        val original = Goldens.fixture("xfa-flow").readBytes()
        // The fixture's data says 182; the rows add up to something else, which the calculate script shows.
        assertEquals("182", savedTotal(original))
        val f = fields(original).getValue(total)
        assertEquals(qtySum(original).toString(), f.value)
        assertTrue(f.readOnly)
    }

    @Test fun changingARowRecalculatesTheTotalAndSavesIt() {
        val original = Goldens.fixture("xfa-flow").readBytes()
        val r = applyEdits(original, listOf(op("order[0].rows[0].row[3].qty[0]", "40")), TestFonts)
        assertEquals(emptyList<String>(), r.warnings)
        val sum = qtySum(r.bytes)
        assertEquals(qtySum(original) - 10 + 40, sum)
        assertEquals(sum.toString(), savedTotal(r.bytes))
        assertEquals(sum.toString(), fields(r.bytes).getValue(total).value)
    }

    private fun savedAddress(bytes: ByteArray): String? {
        val data = loadXfaForm(loadPdf(bytes).doc)!!.doc.data
        return data.children.single { it.name == "form1" }.child("page1")!!.child("address")!!.dataValueText()
    }

    private fun viewFields(bytes: ByteArray, initialize: Boolean) =
        readFields(loadPdf(xfaFormView(bytes, initialize = initialize)!!.bytes).doc).fields.associateBy { it.name }

    @Test fun theInitializeEventSetsTheAddressOnOpeningButNotAfterAFill() {
        val original = Goldens.fixture("xfa-position").readBytes()
        assertTrue(savedAddress(original).isNullOrEmpty())
        assertEquals("Not given yet", viewFields(original, initialize = true).getValue(address).value)

        // After an edit the app shows the saved data without running the initialize events again.
        val typed = applyEdits(original, listOf(op(address, "12 Main St")), TestFonts)
        assertEquals(emptyList<String>(), typed.warnings)
        assertEquals("12 Main St", savedAddress(typed.bytes))
        assertEquals("12 Main St", viewFields(typed.bytes, initialize = false).getValue(address).value)

        // A fill of another field saves the address the initialize event set.
        val other = applyEdits(original, listOf(op("form1[0].page1[0].fullName[0]", "Grace Hopper")), TestFonts)
        assertEquals("Not given yet", savedAddress(other.bytes))
        assertEquals("Not given yet", viewFields(other.bytes, initialize = false).getValue(address).value)

        // A file this app saved is edited without its initialize events: the typed address stays.
        val again = listOf(op("form1[0].page1[0].fullName[0]", "Grace Hopper"))
        assertEquals("12 Main St", savedAddress(applyEdits(typed.bytes, again, TestFonts, xfaInitialize = false).bytes))
        assertEquals("Not given yet", savedAddress(applyEdits(typed.bytes, again, TestFonts).bytes))
    }

    @Test fun anAgeUnder18FailsItsValidateScript() {
        val original = Goldens.fixture("xfa-position").readBytes()
        assertEquals(emptyList<String>(), xfaFormView(original)!!.invalid.map { it.name })
        for ((value, invalid) in listOf("15" to true, "18" to false, "42" to false, "17.5" to true)) {
            val r = applyEdits(original, listOf(op(age, value)), TestFonts)
            assertEquals(value, emptyList<String>(), r.warnings)
            val view = xfaFormView(r.bytes)!!
            assertEquals(value, if (invalid) listOf(age) else emptyList(), view.invalid.map { it.name })
            if (invalid) {
                assertEquals("Age", view.invalid[0].caption)
                assertNull(view.invalid[0].message)
            }
            assertEquals(emptyList<String>(), view.warnings)
        }
    }

    @Test fun onlyFormCalcCalculateValidateAndInitializeScriptsRun() {
        val runs = listOf("xfa-flow", "xfa-position").associateWith { f ->
            xfaScripts(parseXfa(xfaPackets(loadPdf(Goldens.fixture(f).readBytes()).doc)!!)!!).map { "${it.language} ${it.trigger} ${it.runsHere(true)}" }
        }
        assertEquals(listOf("FormCalc calculate true"), runs["xfa-flow"])
        assertEquals(listOf("FormCalc validate true", "FormCalc initialize true", "JavaScript click false"), runs["xfa-position"])
    }
}
