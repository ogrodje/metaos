import type { Translate } from '@/i18n'

// MetaOS's MCP tools, for the Usage page, by what they work on. A tool that's added, renamed, removed or does
// something else changes here too (CLAUDE.md), and so do its description and its group's in the messages, in both
// languages (tools.descriptions.<name>, tools.groups.<id>, usage.spec.ts checks they're there); UsageToolsTest checks the
// names, but not the descriptions. The names are the tools' own, in every language. `member` marks those members use too,
// as MEMBER_TOOLS in Members.kt, which UsageToolsTest also checks; the rest are staff's.

/** The tools' version, as MetaOS gives it to assistants, which `just mcp-tools` writes (McpToolsTest) */
export const TOOLS_VERSION = '1.18.0'

export interface Tool {
  name: string
  description: string
  // Members use it too, not only staff (MEMBER_TOOLS in Members.kt)
  member?: boolean
  // Writers use it too: members the team turned writing posts on for (WRITER_TOOLS in Members.kt)
  writer?: boolean
}

export interface ToolGroup {
  id: string
  title: string
  about: string
  tools: Tool[]
}

/** The groups and their tools, by name: what they're called and what they do are in the messages */
export const TOOL_GROUPS: { id: string, tools: { name: string, member?: boolean, writer?: boolean }[] }[] = [
  {
    id: 'search',
    tools: [
      { name: 'search' },
    ],
  },
  {
    id: 'episodes',
    tools: [
      { name: 'list_episodes', member: true },
      { name: 'get_episode', member: true },
      { name: 'create_episode' },
      { name: 'set_episode_recommended_by' },
      { name: 'update_episode' },
      { name: 'set_episode_status' },
      { name: 'set_episode_link' },
      { name: 'delete_episode' },
      { name: 'restore_episode' },
    ],
  },
  {
    id: 'distribution',
    tools: [
      { name: 'list_episode_distributions' },
      { name: 'list_distributions' },
      { name: 'add_episode_distribution' },
      { name: 'update_episode_distribution' },
      { name: 'remove_episode_distribution' },
      { name: 'refresh_distribution_preview' },
    ],
  },
  {
    id: 'people',
    tools: [
      { name: 'list_people' },
      { name: 'create_person' },
      { name: 'set_person_email' },
      { name: 'set_person_bio' },
      { name: 'set_person_link' },
      { name: 'set_person_team' },
      { name: 'delete_person' },
      { name: 'restore_person' },
      { name: 'list_episode_people' },
      { name: 'assign_person_to_episode' },
      { name: 'remove_person_from_episode' },
      { name: 'confirm_guest' },
      { name: 'list_person_episodes' },
      { name: 'whoami', member: true },
      { name: 'my_episodes', member: true },
      { name: 'list_accounts' },
      { name: 'link_account' },
      { name: 'unlink_account' },
    ],
  },
  {
    id: 'organisations',
    tools: [
      { name: 'list_organisations' },
      { name: 'get_organisation' },
      { name: 'create_organisation' },
      { name: 'update_organisation' },
      { name: 'list_duplicate_organisations' },
      { name: 'merge_organisations' },
      { name: 'delete_organisation' },
      { name: 'restore_organisation' },
      { name: 'list_person_organisations' },
      { name: 'link_person_to_organisation' },
      { name: 'update_person_organisation' },
      { name: 'unlink_person_from_organisation' },
      { name: 'list_episode_supporters' },
      { name: 'link_episode_supporter' },
      { name: 'unlink_episode_supporter' },
    ],
  },
  {
    id: 'events',
    tools: [
      { name: 'list_events', member: true },
      { name: 'create_event' },
      { name: 'update_event' },
      { name: 'refresh_events' },
    ],
  },
  {
    id: 'posts',
    tools: [
      { name: 'list_posts', member: true },
      { name: 'get_post', member: true },
      { name: 'list_post_votes', member: true },
      { name: 'vote_on_post', member: true },
      { name: 'upvote_post', member: true },
      { name: 'downvote_post', member: true },
      { name: 'list_my_posts', writer: true },
      { name: 'create_post', writer: true },
      { name: 'update_post_draft', writer: true },
      { name: 'add_post_image', writer: true },
      { name: 'publish_post', writer: true },
      { name: 'unpublish_post', writer: true },
      { name: 'archive_post', writer: true },
      { name: 'unarchive_post', writer: true },
      { name: 'discard_post_draft', writer: true },
      { name: 'delete_post', writer: true },
      { name: 'set_my_handle', writer: true },
      { name: 'set_person_writer' },
      { name: 'set_person_handle' },
      { name: 'hide_post' },
      { name: 'unhide_post' },
    ],
  },
  {
    id: 'sessions',
    tools: [
      { name: 'list_sessions' },
      { name: 'create_session' },
      { name: 'update_session' },
      { name: 'delete_session' },
      { name: 'restore_session' },
      { name: 'cancel_session' },
      { name: 'reinstate_session' },
      { name: 'list_session_episodes' },
      { name: 'set_episode_session' },
    ],
  },
  {
    id: 'discussion',
    tools: [
      { name: 'list_episode_comments' },
      { name: 'list_session_comments' },
      { name: 'comment_on_episode' },
      { name: 'comment_on_session' },
      { name: 'edit_comment' },
      { name: 'delete_comment' },
      { name: 'list_idea_votes', member: true },
      { name: 'vote_on_idea', member: true },
      { name: 'upvote_idea', member: true },
      { name: 'downvote_idea', member: true },
    ],
  },
  {
    id: 'shows',
    tools: [
      { name: 'list_shows', member: true },
      { name: 'get_show', member: true },
      { name: 'create_show' },
      { name: 'update_show' },
      { name: 'delete_show' },
      { name: 'restore_show' },
      { name: 'list_show_episodes' },
      { name: 'set_episode_show' },
    ],
  },
  {
    id: 'drive',
    tools: [
      { name: 'list_drive_folder' },
      { name: 'search_documents' },
      { name: 'read_document' },
      { name: 'list_episode_documents' },
      { name: 'link_episode_document' },
      { name: 'unlink_episode_document' },
      { name: 'list_session_documents' },
      { name: 'link_session_document' },
      { name: 'unlink_session_document' },
      { name: 'match_episode_documents' },
    ],
  },
  {
    id: 'koofr',
    tools: [
      { name: 'list_koofr_places' },
      { name: 'list_koofr_folder' },
      { name: 'search_koofr' },
      { name: 'read_koofr_file' },
      { name: 'upload_koofr_file' },
      { name: 'create_koofr_folder' },
      { name: 'move_koofr_file' },
      { name: 'list_episode_koofr_folders' },
      { name: 'link_episode_koofr_folder' },
      { name: 'unlink_episode_koofr_folder' },
      { name: 'list_session_koofr_folders' },
      { name: 'link_session_koofr_folder' },
      { name: 'unlink_session_koofr_folder' },
    ],
  },
  {
    id: 'dropbox',
    tools: [
      { name: 'list_dropbox_places' },
      { name: 'list_dropbox_folder' },
      { name: 'search_dropbox' },
      { name: 'read_dropbox_file' },
      { name: 'view_dropbox_image' },
      { name: 'upload_dropbox_file' },
      { name: 'create_dropbox_folder' },
      { name: 'move_dropbox_file' },
      { name: 'list_episode_dropbox_folders' },
      { name: 'link_episode_dropbox_folder' },
      { name: 'unlink_episode_dropbox_folder' },
      { name: 'list_session_dropbox_folders' },
      { name: 'link_session_dropbox_folder' },
      { name: 'unlink_session_dropbox_folder' },
    ],
  },
  {
    id: 'patreon',
    tools: [
      { name: 'list_patreon_tiers' },
      { name: 'list_patreon_members' },
      { name: 'list_patreon_posts' },
      { name: 'list_patreon_drafts' },
      { name: 'get_patreon_post' },
      { name: 'get_patreon_post_media' },
      { name: 'create_patreon_draft' },
      { name: 'update_patreon_post' },
      { name: 'set_patreon_post_media' },
      { name: 'set_patreon_post_image' },
      { name: 'prepare_patreon_post' },
      { name: 'delete_patreon_post' },
      { name: 'get_patreon_job' },
    ],
  },
  {
    id: 'pictures',
    tools: [
      { name: 'start_image_upload' },
      { name: 'set_episode_image' },
      { name: 'remove_episode_image' },
      { name: 'list_episode_images' },
      { name: 'generate_episode_artwork' },
      { name: 'list_artwork_generations' },
      { name: 'get_artwork_generation' },
      { name: 'cancel_artwork_generation' },
      { name: 'view_artwork_draft' },
      { name: 'use_artwork_draft' },
      { name: 'set_person_avatar' },
      { name: 'remove_person_avatar' },
      { name: 'get_person_avatar' },
      { name: 'set_organisation_logo' },
      { name: 'remove_organisation_logo' },
      { name: 'get_organisation_logo' },
    ],
  },
  {
    id: 'media',
    tools: [
      { name: 'list_episode_media' },
      { name: 'update_episode_media' },
      { name: 'remove_episode_media' },
      { name: 'list_episode_video_sources' },
      { name: 'fetch_episode_video' },
      { name: 'fetch_missing_episode_videos' },
      { name: 'list_media_imports' },
      { name: 'get_media_import' },
      { name: 'cancel_media_import' },
    ],
  },
  {
    id: 'transcripts',
    tools: [
      { name: 'transcribe_episode' },
      { name: 'list_transcriptions' },
      { name: 'get_transcription' },
      { name: 'cancel_transcription' },
      { name: 'get_episode_transcript' },
      { name: 'name_transcript_speaker' },
      { name: 'get_transcript_segments' },
      { name: 'update_transcript_segment' },
      { name: 'update_transcript_segments' },
      { name: 'replace_in_transcript' },
      { name: 'list_transcript_edits' },
      { name: 'undo_transcript_change' },
      { name: 'remove_transcript' },
    ],
  },
  {
    id: 'youtube',
    tools: [
      { name: 'get_youtube_channel' },
      { name: 'list_youtube_videos' },
      { name: 'get_youtube_video' },
      { name: 'refresh_youtube_videos' },
      { name: 'upload_youtube_video' },
      { name: 'list_youtube_uploads' },
      { name: 'get_youtube_upload' },
      { name: 'cancel_youtube_upload' },
      { name: 'update_youtube_video' },
      { name: 'set_youtube_video_thumbnail' },
      { name: 'export_youtube_videos' },
      { name: 'get_youtube_export' },
    ],
  },
  {
    id: 'clips',
    tools: [
      { name: 'prepare_episode_for_clips' },
      { name: 'list_clips' },
      { name: 'get_clip' },
      { name: 'create_clip' },
      { name: 'update_clip' },
      { name: 'render_clip' },
      { name: 'cancel_clip' },
      { name: 'remove_clip' },
      { name: 'suggest_clips' },
      { name: 'get_clip_suggestions' },
      { name: 'cancel_clip_suggestions' },
      { name: 'accept_clip' },
      { name: 'get_episode_cameras' },
      { name: 'analyse_cameras' },
      { name: 'set_camera_seat' },
    ],
  },
  {
    id: 'history',
    tools: [
      { name: 'get_history' },
      { name: 'list_recent_changes' },
      { name: 'list_deleted' },
      { name: 'restore_link' },
    ],
  },
]

/** The groups and their tools, as the page's language says what they are and do */
export function toolGroups(t: Translate): ToolGroup[] {
  return TOOL_GROUPS.map((group) => ({
    id: group.id,
    title: t(`tools.groups.${group.id}.title`),
    about: t(`tools.groups.${group.id}.about`),
    tools: group.tools.map(({ name, member, writer }) => ({
      name, description: t(`tools.descriptions.${name}`), member: member === true, writer: writer === true,
    })),
  }))
}
