package io.carreader.core.coding

import io.carreader.core.text.MessageSet

/** Texts of the long coding feature, with their codes (see [io.carreader.core.text.CoreMessages]). */
object CodingMessages : MessageSet() {
    val REFUSED_EMISSION = message(
        "coding_refused_emission",
        "This unit takes part in emission control: its coding is not changed by this app",
    )
    val REFUSED_NO_PROTOCOL = message("coding_refused_no_protocol", "Reading the coding of this unit is not supported")
    val REFUSED_NOT_UDS = message("coding_refused_not_uds", "This unit is not reached through UDS: its coding cannot be read here")
    val VERIFY_FAILED = message(
        "coding_verify_failed",
        "The unit accepted the coding but reads back another one (written {0}, read {1}): restore the saved coding",
    )
    val CHANGED_SINCE_READ = message(
        "coding_changed_since_read",
        "The coding on the car ({1}) is no longer the one the change was planned on ({0}): nothing was written, read it again",
    )
    val NO_FINGERPRINT = message(
        "coding_no_fingerprint",
        "The unit does not give its workshop code (F1A5), which the coding login needs: nothing was written ({0})",
    )
    val WRONG_LENGTH = message("coding_wrong_length", "The new coding has {0} bytes, the unit holds {1}: nothing was written")
    val BACKUP_OTHER_UNIT = message(
        "coding_backup_other_unit",
        "This backup comes from part number {0}, the unit is now part number {1}: it is not restored",
    )
    val UNIT_CHANGED = message("coding_unit_changed", "The coding was read from part number {0}, the unit now answers as part number {1}: nothing was written")
    val BACKUP_NOT_SAVED = message("coding_backup_not_saved", "The coding the unit holds could not be saved, so it could not be restored: nothing was written ({0})")
    val BACKUP_SAME = message("coding_backup_same", "The unit already holds this coding")
    val DESC_WRITE = message("confirm_desc_coding", "Write a new long coding to this unit: {0}. The coding it holds now is saved first and can be restored")
    val DESC_RESTORE = message("confirm_desc_coding_restore", "Put back the coding saved on {0}: {1}")
}
