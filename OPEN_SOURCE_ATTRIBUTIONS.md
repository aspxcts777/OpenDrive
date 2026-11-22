# Open-source attributions

This project may integrate or adapt third-party projects. The entries below
are intended as an audit checklist, not a substitute for checking the exact
revision and license files included in the final distribution.

## xcertplay
- Upstream: https://github.com/shilapi/xcertplay
- Preserve the upstream copyright notices and license.
- Verify the license and all bundled dependencies at the exact commit used.

## OpenHeadunit
- Upstream: https://github.com/andreknieriem/open-headunit
- Preserve the upstream copyright notices and license.
- Verify the license and all bundled dependencies at the exact commit used.

## Rust dependencies
- Generate and review `cargo deny` / `cargo license` reports before release.
- Include required license texts and notices for redistributed dependencies.

The root `LICENSE` applies to original OpenDrive code only. It does not replace
or override any upstream or dependency licence. Record exact commit hashes,
modifications, copyright notices, licence texts, and dependency obligations
for every imported component before distribution.

## Distribution checklist
- [ ] Confirm the exact upstream commit and its licence file.
- [ ] Preserve upstream copyright and licence notices.
- [ ] Review all bundled and transitive dependency licences.
- [ ] Document modifications to imported code.
- [ ] Assess compatibility and source-distribution obligations for the combined
      application, including any network-use obligations.
- [ ] Include required licence texts and notices in release packages.
