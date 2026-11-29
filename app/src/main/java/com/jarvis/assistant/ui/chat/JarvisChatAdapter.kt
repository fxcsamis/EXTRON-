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

        fun bind(turn: ChatTurn) {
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

                addThumbs(context, turn)

                binding.btnAssistantPlay.setOnClickListener {
                    com.jarvis.assistant.ui.popup.HudPopup.toast(context, "Playing response...")
                }
            } else {
                binding.layoutAssistantContainer.visibility = View.GONE
            }
        }

        /** 👍 / 👎 under every ARKITAK reply: the clearest way to tell it what helped. Built in code, once per row. */
        private fun addThumbs(context: Context, turn: ChatTurn) {
            val row = binding.btnAssistantCopy.parent as? ViewGroup ?: return
            val up = (row.findViewWithTag<TextView>("thumb_up")) ?: TextView(context).apply {
                tag = "thumb_up"; text = "👍"; textSize = 18f; setPadding(18, 6, 18, 6); row.addView(this)
            }
            val down = (row.findViewWithTag<TextView>("thumb_down")) ?: TextView(context).apply {
                tag = "thumb_down"; text = "👎"; textSize = 18f; setPadding(18, 6, 18, 6); row.addView(this)
            }
            fun paint() {
                val r = com.jarvis.assistant.selfimprove.SelfImprove.ratingFor(context, turn.id)
                up.alpha = if (r == 1) 1f else 0.35f
                down.alpha = if (r == -1) 1f else 0.35f
            }
            paint()
            up.setOnClickListener {
                com.jarvis.assistant.selfimprove.SelfImprove.rate(context, turn, 1); paint()
                com.jarvis.assistant.ui.popup.HudPopup.toast(context, "ধন্যবাদ, ARKITAK এটা থেকে শিখবে")
            }
            down.setOnClickListener {
                com.jarvis.assistant.selfimprove.SelfImprove.rate(context, turn, -1); paint()
                com.jarvis.assistant.ui.popup.HudPopup.toast(context, "বুঝেছি, পরের বার আরও ভালো করার চেষ্টা করব")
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
