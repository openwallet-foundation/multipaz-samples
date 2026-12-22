document.addEventListener("DOMContentLoaded", function () {
  var cfg = document.getElementById("cfg");
  var useStatus = document.getElementById("use_status_list");
  var useId = document.getElementById("use_identifier_list");
  if (!cfg || !useStatus || !useId) {
    return;
  }
  function syncRevocationDefaults() {
    var isMdoc = cfg.value === "mDL";
    if (isMdoc) {
      useId.disabled = false;
      useId.checked = true;
      useStatus.checked = false;
    } else {
      useId.checked = false;
      useId.disabled = true;
      useStatus.checked = true;
    }
  }
  cfg.addEventListener("change", syncRevocationDefaults);
  syncRevocationDefaults();
});
