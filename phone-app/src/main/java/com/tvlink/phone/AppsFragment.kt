package com.tvlink.phone

import android.graphics.Bitmap
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tvlink.phone.databinding.FragmentAppsBinding
import com.tvlink.phone.databinding.ItemTvAppBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class AppsFragment : Fragment() {

    private var _binding: FragmentAppsBinding? = null
    private val binding get() = _binding!!

    private lateinit var appsAdapter: AppsAdapter
    private var allApps: List<TvAppItem> = emptyList()

    companion object {
        private val iconCache = LruCache<String, Bitmap>(80)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAppsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        appsAdapter = AppsAdapter(
            scope = viewLifecycleOwner.lifecycleScope,
            onLaunch = { app ->
                if (TvClient.isConnected()) {
                    TvClient.launchApp(app.pkg)
                    Toast.makeText(requireContext(), "Запуск на ТВ: ${app.name}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(requireContext(), "Нет подключения к RemoteTV-TV", Toast.LENGTH_SHORT).show()
                }
            }
        )
        binding.rvApps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvApps.adapter = appsAdapter

        binding.btnRefreshApps.setOnClickListener {
            if (TvClient.isConnected()) {
                TvClient.requestApps()
            } else {
                (activity as? MainActivity)?.openConnectDialog()
            }
        }

        binding.etSearchApps.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                applyFilter()
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    TvClient.connectionStatus.collect { status ->
                        if (status is ConnectionStatus.Connected) {
                            TvClient.requestApps()
                        } else {
                            allApps = emptyList()
                            applyFilter()
                        }
                    }
                }
                launch {
                    TvClient.tvApps.collect { apps ->
                        allApps = apps
                        applyFilter()
                    }
                }
            }
        }
    }

    private fun applyFilter() {
        val query = binding.etSearchApps.text?.toString()?.trim().orEmpty()
        val filtered = if (query.isEmpty()) {
            allApps
        } else {
            allApps.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.pkg.contains(query, ignoreCase = true)
            }
        }
        appsAdapter.submit(filtered)
        binding.tvAppsEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.tvAppsEmpty.text = when {
            !TvClient.isConnected() -> "Подключитесь к RemoteTV-TV, чтобы увидеть установленные приложения."
            allApps.isEmpty() -> "Загрузка списка приложений с Android TV..."
            else -> "Ничего не найдено по запросу «$query»."
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class AppsAdapter(
        private val scope: CoroutineScope,
        private val onLaunch: (TvAppItem) -> Unit
    ) : RecyclerView.Adapter<AppsAdapter.VH>() {

        private val items = mutableListOf<TvAppItem>()

        fun submit(list: List<TvAppItem>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemTvAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val app = items[position]
            val ctx = holder.itemView.context
            holder.binding.tvAppName.text = app.name
            holder.binding.tvAppPkg.text = app.pkg
            holder.binding.ivAppIcon.tag = app.pkg

            val isFav = PhonePrefs.isFavoriteApp(ctx, app.pkg)
            holder.binding.btnFavApp.text = if (isFav) "★" else "☆"
            holder.binding.btnFavApp.setOnClickListener {
                val added = PhonePrefs.toggleFavoriteApp(ctx, app)
                holder.binding.btnFavApp.text = if (added) "★" else "☆"
                Toast.makeText(
                    ctx,
                    if (added) "Добавлено в избранное на пульте: ${app.name}" else "Убрано из избранного: ${app.name}",
                    Toast.LENGTH_SHORT
                ).show()
            }

            val cached = iconCache.get(app.pkg)
            if (cached != null) {
                holder.binding.ivAppIcon.setImageBitmap(cached)
            } else {
                holder.binding.ivAppIcon.setImageResource(R.drawable.ic_apps)
                scope.launch {
                    val bmp = TvClient.fetchAppIcon(app.pkg)
                    if (bmp != null) {
                        iconCache.put(app.pkg, bmp)
                        if (holder.binding.ivAppIcon.tag == app.pkg) {
                            holder.binding.ivAppIcon.setImageBitmap(bmp)
                        }
                    }
                }
            }

            holder.binding.root.setOnClickListener { onLaunch(app) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemTvAppBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
