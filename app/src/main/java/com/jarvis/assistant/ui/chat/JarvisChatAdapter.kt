package com.jarvis.assistant.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.databinding.ItemNairaChatMessageBinding

class JarvisChatAdapter(
    private val onEditUserMessage: ((String) -> Unit)? = null
) : ListAdapter<ChatTurn, JarvisChatAdapter.MessageViewHolder>(DiffCallback) {

    companion object DiffCallback : DiffUtil.ItemCallback<ChatTurn>() {
        override fun areItemsTheSame(oldItem: ChatTurn, newItem: ChatTurn): Boolean = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: ChatTurn, newItem: ChatTurn): Boolean = oldItem == newItem
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val binding = ItemNairaChatMessageBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return MessageViewHolder(binding)
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class MessageViewHolder(
        private val binding: ItemNairaChatMessageBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private val thumbUp: TextView?
        private val thumbDown: TextView?
        private var boundTurn: ChatTurn? = null

        init {
            val row = binding.btnAssistantCopy.parent as? ViewGroup
            val ctx = binding.root.context
            if (row != null) {
                thumbUp = (row.findViewWithTag<TextView>("thumb_up")) ?: TextView(ctx).apply {
                    tag = "thumb_up"; text = "👍"; textSize = 18f; setPadding(18, 6, 18, 6); row.addView(this)
                }
                thumbDown = (row.findViewWithTag<TextView>("thumb_down")) ?: TextView(ctx).apply {
                    tag = "thumb_down"; text = "👎"; textSize = 18f; setPadding(18, 6, 18, 6); row.addView(this)
                }
                thumbUp.setOnClickListener {
                    val turn = boundTurn ?: return@setOnClickListener
                    com.jarvis.assistant.selfimprove.SelfImprove.rate(ctx, turn, 1)
                    paintThumbs(ctx, turn.id)
                    com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, "ধন্যবাদ, ARKITAK এটা থেকে শিখবে")
                }
                thumbDown.setOnClickListener {
                    val turn = boundTurn ?: return@setOnClickListener
                    com.jarvis.assistant.selfimprove.SelfImprove.rate(ctx, turn, -1)
                    paintThumbs(ctx, turn.id)
                    com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, "বুঝেছি, পরের বার আরও ভালো করার চেষ্টা করব")
                }
            } else {
                thumbUp = null
                thumbDown = null
            }
        }

        private fun paintThumbs(context: Context, turnId: String) {
            val r = com.jarvis.assistant.selfimprove.SelfImprove.ratingFor(context, turnId)
            thumbUp?.alpha = if (r == 1) 1f else 0.35f
            thumbDown?.alpha = if (r == -1) 1f else 0.35f
        }

        fun bind(turn: ChatTurn) {
            boundTurn = turn
            val context = binding.root.context

            // User Bubble
            if (turn.userTranscript.isNotBlank()) {
                binding.layoutUserContainer.visibility = View.VISIBLE
                binding.tvUserMessage.text = turn.userTranscript

                when (turn.resolvedStatus) {
                    ChatTurn.STATUS_PROCESSING -> {
                        binding.tvUserStatusTick.text = context.getString(com.jarvis.assistant.R.string.chat_status_processing)
                        binding.tvUserStatusTick.setTextColor(0xFFFACC15.toInt())
                        binding.tvUserStatusTick.contentDescription = "Sending message"
                    }
                    ChatTurn.STATUS_FAILED -> {
                        binding.tvUserStatusTick.text = context.getString(com.jarvis.assistant.R.string.chat_status_failed)
                        binding.tvUserStatusTick.setTextColor(0xFFEF4444.toInt())
                        binding.tvUserStatusTick.contentDescription = "Failed to deliver message"
                    }
                    else -> {
                        binding.tvUserStatusTick.text = context.getString(com.jarvis.assistant.R.string.chat_status_success)
                        binding.tvUserStatusTick.setTextColor(0xFF22C55E.toInt())
                        binding.tvUserStatusTick.contentDescription = "Response received"
                    }
                }
                binding.tvUserStatusTick.visibility = View.VISIBLE

                binding.btnUserCopy.setOnClickListener {
                    copyToClipboard(context, "User message", turn.userTranscript)
                }

                binding.btnUserEdit.setOnClickListener {
                    onEditUserMessage?.invoke(turn.userTranscript)
                }
            } else {
                binding.layoutUserContainer.visibility = View.GONE
            }

            // Assistant Bubble
            if (turn.jarvisResponse.isNotBlank()) {
                binding.layoutAssistantContainer.visibility = View.VISIBLE
                binding.tvAssistantMessage.text = turn.jarvisResponse

                binding.btnAssistantCopy.setOnClickListener {
                    copyToClipboard(context, "ARKITAK response", turn.jarvisResponse)
                }

                paintThumbs(context, turn.id)

                binding.btnAssistantPlay.setOnClickListener {
                    com.jarvis.assistant.ui.popup.HudPopup.toast(context, "Playing response...")
                }
            } else {
                binding.layoutAssistantContainer.visibility = View.GONE
            }
        }

        private fun copyToClipboard(context: Context, label: String, text: String) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText(label, text)
            clipboard.setPrimaryClip(clip)
            com.jarvis.assistant.ui.popup.HudPopup.toast(context, "Copied to clipboard")
        }
    }
}
