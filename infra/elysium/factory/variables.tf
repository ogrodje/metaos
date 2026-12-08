variable "factory_users" {
  description = "Who has a Canvas, and gets into the team's: {\"<name>\": {\"email\": \"<email>\", \"github\": \"<login>\", \"discord\": \"<user ID>\"}, ...}, discord optional (Discord, ../README.md). FACTORY_USERS, a secret (secretspec.toml), never in this public repository"
  type        = string
  sensitive   = true

  validation {
    condition = alltrue([
      for name, user in jsondecode(var.factory_users) :
      can(regex("^[a-z][a-z0-9]{0,19}$", name)) && can(regex("@", user.email)) && can(regex("^[A-Za-z0-9-]+$", user.github)) &&
      # A Discord user ID, a snowflake, as its Copy User ID gives it; or none
      can(regex("^(?:[0-9]{17,20})?$", try(user.discord, "")))
    ]) && length(jsondecode(var.factory_users)) > 0
    error_message = "FACTORY_USERS: a JSON object of names (lowercase letters and digits, from a letter) to {email, github, discord}, discord optional (a Discord user ID, digits), at least one."
  }
}

variable "storage_class" {
  # VKE's classes: vultr-block-storage(-retain) and vultr-vfs-storage(-retain) are NVMe, the -hdd ones HDD
  description = "StorageClass of Agent Canvas' volume: Vultr's NVMe block storage"
  type        = string
  default     = "vultr-block-storage"
}

variable "personal_canvases" {
  description = "A Canvas of each person's own in FACTORY_USERS, beside the team's (canvas.tf). Off: everyone works in the team's, Linear's and GitHub's requests too"
  type        = bool
  default     = false
}

variable "team_volume_size" {
  description = "The team Canvas' volume: settings, conversations, the agents' checkouts. It grows in place, never shrinks"
  type        = string
  default     = "50Gi"
}

variable "canvas_image" {
  description = "The Canvases' image: Elysium's (elysium/canvas/Dockerfile), which CI pushes to the Vultr registry; `just canvas-image` says its tag"
  type        = string
  default     = "ams.vultrcr.com/ogrodje/elysium-canvas:1.48.0-c56ed4b3"
}

variable "preview_slots" {
  description = "How many previews can run at once (previews.tf): preview-1.ogrodje.dev and on, each up to 2.25 GiB"
  type        = number
  default     = 2
}

variable "kubernetes" {
  description = "The cluster's API, its CA certificate (PEM) and a token, in place of Vultr's kubeconfig: CI's, the service account elysium-terraform's (`just elysium-ci-credentials`). Unset, Vultr's, with VULTR_API_KEY"
  type = object({
    host  = string
    ca    = string
    token = string
  })
  default   = null
  sensitive = true
}

# Discord (linear-bridge.tf, ../README.md "Elysium in Discord"): IDs as Discord's Copy ID gives them, with Developer Mode
# on. Not secret, as anyone in the guild sees them; the bot's token is (set_secrets.sh)
variable "discord_guild_id" {
  description = "Ogrodje's Discord server (guild), where /elysium is and whose messages the bridge reads"
  type        = string
  default     = "1012293225878392833"
}

variable "discord_tasks_channel_id" {
  description = "The forum whose new posts are tasks for Elysium, and where /elysium task makes its posts. Empty: none, so only replies in earlier threads, /elysium status and previews"
  type        = string
  default     = "1579995909390082152" # #elysium, a forum in ⚡ Staff
}

variable "discord_notify_channel_id" {
  description = "Where the deploys, new Sentry issues and Elysium's looks into them are posted. Empty: they aren't"
  type        = string
  default     = "1579995154406703154" # #elysium-log, in ⚡ Staff
}
