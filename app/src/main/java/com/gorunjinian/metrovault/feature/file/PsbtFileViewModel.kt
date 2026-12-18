package com.gorunjinian.metrovault.feature.file

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers

/** Keeps the [PsbtFileTransfers] of the app's one activity, across its recreation but not its end. */
class PsbtFileViewModel : ViewModel() {
    val transfers = PsbtFileTransfers(viewModelScope)
}
