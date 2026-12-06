package com.scanx.app

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.Executors

/** Receipts saved from scans, with a running total and CSV export. */
class ExpensesActivity : LockedActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private var items: List<Expense> = emptyList()
    private val adapter = Adapter()
    private lateinit var summary: TextView
    private lateinit var empty: TextView
    private val money = NumberFormat.getNumberInstance(Locale.getDefault()).apply {
        minimumFractionDigits = 2
        maximumFractionDigits = 2
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_expenses)
        summary = findViewById(R.id.summary)
        empty = findViewById(R.id.empty)
        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<Button>(R.id.exportBtn).setOnClickListener { export() }
        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@ExpensesActivity)
            adapter = this@ExpensesActivity.adapter
        }
        load()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun <T> background(work: () -> T, done: (T) -> Unit) {
        io.execute {
            val outcome = try { Result.success(work()) } catch (e: Throwable) { Result.failure(e) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                outcome.onSuccess(done).onFailure {
                    Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun load() {
        background({ ExpenseStore.list(this) }) { list ->
            items = list
            adapter.notifyDataSetChanged()
            empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            findViewById<View>(R.id.exportBtn).isEnabled = list.isNotEmpty()
            summary.text = if (list.isEmpty()) "" else getString(
                R.string.expenses_total, money.format(list.sumOf { it.amount }),
                resources.getQuantityString(R.plurals.expense_count, list.size, list.size)
            )
        }
    }

    private fun export() {
        if (items.isEmpty()) return
        background({ Exporter.saveCsv(this, ExpenseStore.csv(items), "ScanX_expenses") }) { file ->
            Toast.makeText(this, R.string.csv_saved, Toast.LENGTH_SHORT).show()
            try {
                Lock.expectingReturn = true
                startActivity(Intent.createChooser(Exporter.shareFileIntent(this, file, "text/csv"), null))
            } catch (_: Exception) {
            }
        }
    }

    private fun confirmDelete(e: Expense) {
        MaterialAlertDialogBuilder(this)
            .setTitle(e.vendor.ifEmpty { e.date })
            .setMessage(R.string.delete_expense)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> background({ ExpenseStore.delete(this, e.id) }) { load() } }
            .show()
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val vendor: TextView = v.findViewById(R.id.vendor)
            val date: TextView = v.findViewById(R.id.date)
            val amount: TextView = v.findViewById(R.id.amount)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_expense, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: Holder, position: Int) {
            val e = items[position]
            h.vendor.text = e.vendor.ifEmpty { "—" }
            h.date.text = e.date
            h.amount.text = money.format(e.amount)
            h.itemView.setOnLongClickListener { confirmDelete(e); true }
            h.itemView.setOnClickListener { confirmDelete(e) }
        }
    }
}
