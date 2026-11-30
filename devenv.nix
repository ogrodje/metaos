{
  pkgs,
  lib,
  config,
  inputs,
  ...
}: let
  unstable = import inputs.unstable-nixpkgs {
    inherit (pkgs.stdenv) system;
    config.allowUnfree = true; 
  };
in {
  cachix.enable = false;
  name = "metaos";

  languages.java = {
    enable = true;
    jdk.package = unstable.jdk25_headless;
    gradle.enable = true;
    gradle.package = unstable.gradle_9;
    lsp.enable = true;
  };

  languages.javascript = {
    enable = true;
    directory = "./fe";
    package = unstable.nodejs_26;
    nodejs.enable = true;
    yarn.enable = true;
    # `yarn install` in fe/ on entering the shell, when yarn.lock has changed
    yarn.install.enable = true;
    yarn.package = unstable.yarn-berry;
  };

  # `devenv up`: Nuxt's dev server for fe/, which renders pages on the server as production does, with hot reload, on
  # http://localhost:5173, from MetaOS on :8080 (NUXT_METAOS_URL points it at another)
  processes.fe = {
    exec = "yarn dev";
    cwd = "${config.devenv.root}/fe";
  };

  packages = [
    pkgs.git
    pkgs.kubectl
    pkgs.kubectx
    pkgs.kubernetes-helm
    pkgs.kustomize
    pkgs.just
    # gcloud, for Google Cloud (just storage-key, infra/gcp's sign-in)
    pkgs.google-cloud-sdk
    # ffprobe, which reads what's in an episode's video and audio (MediaProbe.kt), as MetaOS's image has it; and ffmpeg,
    # with which MediaProbeTest makes files for it
    pkgs.ffmpeg-headless
    # Terraform, for infra/; unfree (BUSL), which `unstable` allows. tflint checks it (infra/.tflint.hcl, just tflint)
    unstable.terraform
    unstable.tflint
    # The secrets (secretspec.toml): secretspec reads them from 1Password through its CLI, `op`, which signs in with the
    # 1Password app (Settings > Developer > Integrate with 1Password CLI)
    unstable.secretspec
    unstable._1password-cli
  ];

  env = {
    METAOS_ENV = "development";
    TESTCONTAINERS_REUSE_ENABLE = "true";
    # secretspec.toml's one profile, also for `secretspec` run by hand in the shell
    SECRETSPEC_PROFILE = "default";
  };

  # The secrets come from 1Password as the shell starts, not through devenv.yaml's secretspec integration: that one
  # hands them to Nix's evaluation, and `env` would then put them in /nix/store, which every user of the machine can
  # read. The first call after a while sometimes fails at once, as 1Password's CLI session has lapsed, so it's tried
  # twice. Without 1Password (locked, offline), the shell starts without them and says so: `direnv reload` tries again.
  #
  # A machine's shells share what one of them read for 12 hours, in a file of the user's own: in $XDG_RUNTIME_DIR on
  # Linux (a tmpfs, gone at logout and reboot), else in $TMPDIR (macOS's per-user temp directory, 0700), by scope and
  # secretspec.toml, so a new secret there is read at once. Every service account of the 1Password account shares
  # 1,000 requests a day, CI's too, and a shell is ~80 of them for its 72 secrets (~20 for nuc8's 15): the laptop's
  # dozens of shells a day and nuc8's hundreds used up the day for everyone (2026-11-27). Shells that start together
  # wait for the first one's read, up to 30 s, rather than each reading 1Password. A read that failed isn't kept.
  # After `secretspec set`, `METAOS_SECRETS_REFRESH=1 direnv reload` reads them again.
  enterShell = ''
    # METAOS_SECRETS_SCOPE=dev on a machine that may only read Ogrodje-Dev, e.g. nuc8 (secretspec.toml's [scopes.dev])
    _secretspec_load() {
      secretspec export --profile default --format shell --reason "devenv shell" \
        ''${METAOS_SECRETS_SCOPE:+--scope "$METAOS_SECRETS_SCOPE"} 2>/dev/null
    }
    _secrets_dir=''${XDG_RUNTIME_DIR:-''${TMPDIR:-}}
    _secrets_cache=
    _secrets_locked=
    if [ -n "$_secrets_dir" ] && [ -d "$_secrets_dir" ] && [ -O "$_secrets_dir" ]; then
      _secrets_cache="''${_secrets_dir%/}/metaos-secrets-$({ printf '%s\n' "''${METAOS_SECRETS_SCOPE:-}"
        cat "''${DEVENV_ROOT:-.}/secretspec.toml"; } | cksum | cut -d' ' -f1)"
      # What's past its 12 hours goes, other worktrees' too, and a lock a killed shell left
      find "$_secrets_dir" -maxdepth 1 -name 'metaos-secrets-*.sh' -mmin +720 -delete 2>/dev/null
      find "$_secrets_dir" -maxdepth 1 -name 'metaos-secrets-*.lock' -mmin +2 -exec rmdir {} + 2>/dev/null
      if [ -n "''${METAOS_SECRETS_REFRESH:-}" ]; then rm -f "$_secrets_cache.sh"; fi
      _i=0
      while [ ! -s "$_secrets_cache.sh" ]; do
        if mkdir "$_secrets_cache.lock" 2>/dev/null; then _secrets_locked=1; break; fi
        if [ "$_i" -ge 60 ]; then break; fi
        sleep 0.5
        _i=$((_i + 1))
      done
    fi
    if [ -n "$_secrets_cache" ] && [ -s "$_secrets_cache.sh" ]; then
      . "$_secrets_cache.sh"
    elif _secrets=$(_secretspec_load) || { sleep 1; _secrets=$(_secretspec_load); }; then
      eval "$_secrets"
      if [ -n "$_secrets_cache" ]; then
        (umask 077 && printf '%s\n' "$_secrets" > "$_secrets_cache.$$" && mv -f "$_secrets_cache.$$" "$_secrets_cache.sh")
      fi
    else
      echo "secretspec: couldn't read MetaOS's secrets from 1Password (is the app unlocked?); see secretspec check" >&2
    fi
    if [ -n "$_secrets_locked" ]; then rmdir "$_secrets_cache.lock" 2>/dev/null; fi
    unset _secrets _secrets_dir _secrets_cache _secrets_locked _i
    unset -f _secretspec_load
  '';
}
