package app.renkan.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class LibraryScreenTest {

    @Test
    fun emptyLibraryShowsHeadingWithoutActionsInLightAndDarkThemes() {
        for (darkTheme in listOf(false, true)) {
            runComposeUiTest {
                setContent { RenkanApp(darkTheme = darkTheme) }

                onNode(isHeading() and hasText("Your library is empty")).assertIsDisplayed()
                onAllNodesWithText("Library").assertCountEquals(1)
                onAllNodes(hasClickAction()).assertCountEquals(0)
            }
        }
    }
}
