/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledListScope
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem

@Composable
fun StyledListScope.hearingHealthSettings(
    hasPPECapability: Boolean,
    showHearingAid: Boolean,
    navigateToHearingProtection: () -> Unit,
    navigateToHearingAid: () -> Unit
) {
    if (hasPPECapability) {
        styledListItem(
            contentText = stringResource(R.string.hearing_protection),
            onClick = navigateToHearingProtection
        )
    }
    if (showHearingAid) {
        styledListItem(
            contentText = stringResource(R.string.hearing_aid),
            onClick = navigateToHearingAid
        )
    }
}
