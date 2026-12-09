# Kitsune module template

Try the metadata-only example from the repository root. The versioned capability
checks in `customize.sh` run when a module includes a feature that needs them.

```sh
cd tools/module-template
python3 -m zipfile -c kitsune-example.zip module.prop customize.sh
python3 -m zipfile -l kitsune-example.zip
```

The ZIP should list `module.prop` and `customize.sh` at its root. Copy it to the
device, open **Modules → Install from storage**, select the ZIP and confirm.
Look for **Done** and the **Kitsune module example** entry. Restart to activate it.
To clean up, remove the example from Modules and restart.

For your own module, copy both files into a new directory and give it a unique
ID and your own metadata. From that directory, package the two files and your
payload as top-level entries. For example, append `system` to the archive command
to include a `system/` tree of regular files. Keep the capability guards when
adding customization. The manager supplies the installer for local ZIPs. Custom
recovery packaging requires separate installer files. [Packaging guide](../../docs/guides.md#magisk-module-installer)

Read [the module contract](../../docs/module-contract.md) before using `root/`,
`early-mount/`, `initrc.d` or `boot-completed.sh`. Early mounting additionally
requires a successful runtime route check. Test installation, an interrupted
update, disable/remove, boot order and recovery on a disposable target.

This replaces the version-suffix and numeric-version guards from the historical
Kitsune module-template ZIP. Its immutable original bytes and digest remain in
[the historical record](../../docs/port-history/module-template.json). Do not
silently download or execute that old template as a current SDK. In particular,
its arbitrary init-RC example needs migration to a namespaced, bounded service.

Former Lite users should start with all modules disabled and explicitly enable
one verified module at a time. There is no separate Lite module runtime or an
automatic activation of previously unsupported modules.
