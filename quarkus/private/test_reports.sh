# Shared report publication for one-shot and retained Quarkus test execution.

_write_bazel_test_xml() {
  local output="$1"
  local reports_dir="$2"
  local report_list
  local tmp_output="${output}.tmp.$$"
  local merge_failed=0

  report_list=$(mktemp "$TEST_TMPDIR/junit-report-list.XXXXXX")
  if ! find "$reports_dir" -maxdepth 1 -type f -name 'TEST-*.xml' -print |
      LC_ALL=C sort > "$report_list"; then
    rm -f "$report_list"
    return 1
  fi
  if [ ! -s "$report_list" ]; then
    rm -f "$report_list"
    return 1
  fi

  mkdir -p "$(dirname "$output")"
  {
    printf '%s\n' '<?xml version="1.0" encoding="UTF-8"?>'
    printf '%s\n' '<testsuites>'
    while IFS= read -r report; do
      if ! tail -n +2 "$report"; then
        merge_failed=1
        break
      fi
    done < "$report_list"
    printf '%s\n' '</testsuites>'
  } > "$tmp_output"
  rm -f "$report_list"

  if [ "$merge_failed" -ne 0 ]; then
    rm -f "$tmp_output"
    return 1
  fi
  mv "$tmp_output" "$output"
}
