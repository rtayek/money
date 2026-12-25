package money;
import java.awt.AWTEvent;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.AWTEventListener;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JOptionPane;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
/** Reads a Quicken Simplifi transaction CSV export and plots total spending by
 * category as a horizontal bar chart. No external dependencies (pure Swing).
 *
 * Run: java --enable-preview -p . -m money/money.SpendingPlot
 * [--main-categories] [--include-partial-month] [file.csv] or
 * from Eclipse just run this class; if no file is given a chooser opens. */
public final class SpendingPlot {
	/** One spending category and its total (a positive dollar amount). */
	record CategoryTotal(String category,double total) {}
	/** Monthly average and variability for one spending category. */
	record CategoryDeviation(String category,double average,double standardDeviation,double maxDeviation,double maxSpending,double percentage) {}
	/** A transaction; spending outflows are positive and merchant credits are negative. */
	record Transaction(LocalDate date,String category,String payee,String note,double amount) {}
	record Options(Path csv,boolean mainCategoriesOnly,boolean includePartialMonth) {}
	record RemovedSeries(String pane,String category) {}
	record ChartSelection(boolean subcategories,boolean allHistory,int months,boolean includePartialMonth) {}
	/** A repeated fixed-amount payment that deserves recurring-charge
	 * review. */
	record RecurringCandidate(String payee,double amount,String cadence,int occurrences,LocalDate firstDate,LocalDate lastDate,double annualizedAmount,
			String category,String status) {}
	/** True if a category should be excluded from the deviation pane. */
	private static boolean isDeviationExcluded(String category) {
		for(String prefix:deviationExcluded)
			if(category.equals(prefix)||category.startsWith(prefix+":")) return true;
		return false;
	}
	/** Uses ./all.csv if present, otherwise opens a file chooser. */
	private static Path chooseOrDefault() {
		Path defaultCsv=Path.of("all.csv");
		return Files.exists(defaultCsv)?defaultCsv:chooseFile();
	}
	// ---- CSV loading ------------------------------------------------------
	/** Parses every row of the CSV, reports duplicate pairs before filtering,
	 * removes charge/reversal pairs, drops excluded rows, and removes mirrored
	 * account duplicates. Every month and category is kept, and the amount
	 * keeps its original CSV sign (negative = money out). */
	static List<Transaction> loadAllTransactions(Path csv) {
		return loadAllTransactions(csv,duplicatePairsOutput);
	}
	static List<Transaction> loadAllTransactions(Path csv,Path duplicateReport) {
		List<String> lines;
		try {
			lines=Files.readAllLines(csv,StandardCharsets.UTF_8);
		} catch(IOException e) {
			throw new UncheckedIOException("Could not read "+csv,e);
		}
		if(lines.isEmpty()) {
			writeDuplicatePairs(List.of(),duplicateReport);
			return List.of();
		}
		List<String> header=parseCsvLine(lines.get(0));
		int dateCol=indexOfHeader(header,"Date");
		int catCol=indexOfHeader(header,"Category");
		int amtCol=indexOfHeader(header,"Amount");
		int exclCol=indexOfHeader(header,"Exclusion");
		int payeeCol=indexOfHeader(header,"Payee");
		int noteCol=indexOfHeader(header,"Notes");
		int acctCol=indexOfHeader(header,"Account");
		if(catCol<0||amtCol<0) { throw new IllegalStateException("CSV must have 'Category' and 'Amount' columns; found: "+header); }
		List<Row> rows=new ArrayList<>();
		for(int i=1;i<lines.size();i++) {
			String raw=lines.get(i);
			if(raw.isBlank()) continue;
			List<String> fields=parseCsvLine(raw);
			if(amtCol>=fields.size()||catCol>=fields.size()) continue;
			String exclusion=exclCol>=0&&exclCol<fields.size()?fields.get(exclCol).strip():"";
			double amount=parseAmount(fields.get(amtCol));
			String category=fields.get(catCol).strip();
			if(category.isEmpty()) category="(Uncategorized)";
			LocalDate date=(dateCol>=0&&dateCol<fields.size())?parseDate(fields.get(dateCol)):null;
			String payee=(payeeCol>=0&&payeeCol<fields.size())?fields.get(payeeCol).strip():"";
			String note=(noteCol>=0&&noteCol<fields.size())?fields.get(noteCol).strip():"";
			String account=(acctCol>=0&&acctCol<fields.size())?fields.get(acctCol).strip():"";
			rows.add(new Row(account,new Transaction(date,category,payee,note,amount),exclusion));
		}
		writeDuplicatePairs(rows,duplicateReport);
		List<Row> withoutReversals=withoutReversalPairs(rows);
		List<Row> included=new ArrayList<>();
		for(Row row:withoutReversals)
			if(!row.excluded()||merchantCreditCategory(row.txn())!=null) included.add(row);
		return withoutMirroredDuplicates(included);
	}
	static List<Row> withoutReversalPairs(List<Row> rows) {
		Map<String,List<Integer>> byAccountAndAmount=new LinkedHashMap<>();
		for(int i=0;i<rows.size();i++) {
			Row row=rows.get(i);
			long cents=Math.abs(Math.round(row.txn().amount()*100));
			String key=row.account().strip().toLowerCase(Locale.ROOT)+"|"+cents;
			byAccountAndAmount.computeIfAbsent(key,_->new ArrayList<>()).add(i);
		}
		Map<Integer,List<Integer>> partners=new LinkedHashMap<>();
		for(List<Integer> candidates:byAccountAndAmount.values()) {
			for(int i:candidates) {
				Transaction charge=rows.get(i).txn();
				if(charge.amount()>=0||charge.date()==null||rows.get(i).account().isBlank()) continue;
				for(int j:candidates) {
					Transaction credit=rows.get(j).txn();
					if(credit.amount()<=0||credit.date()==null) continue;
					long days=Math.abs(ChronoUnit.DAYS.between(charge.date(),credit.date()));
					if(days>reversalMaxDays||(!looksLikeReversal(charge.payee())&&!looksLikeReversal(credit.payee()))) continue;
					String merchant=reversalMerchant(charge.payee());
					if(merchant.isEmpty()||!merchant.equals(reversalMerchant(credit.payee()))) continue;
					partners.computeIfAbsent(i,key->new ArrayList<>()).add(j);
					partners.computeIfAbsent(j,key->new ArrayList<>()).add(i);
				}
			}
		}
		boolean[] removed=new boolean[rows.size()];
		int pairs=0;
		for(var entry:partners.entrySet()) {
			int index=entry.getKey();
			if(removed[index]||entry.getValue().size()!=1) continue;
			int partner=entry.getValue().get(0);
			if(partners.get(partner).size()!=1) continue;
			removed[index]=true;
			removed[partner]=true;
			pairs++;
		}
		if(pairs>0) System.out.printf("Ignored %d charge/reversal pair(s).%n",pairs);
		List<Row> out=new ArrayList<>(rows.size()-pairs*2);
		for(int i=0;i<rows.size();i++)
			if(!removed[i]) out.add(rows.get(i));
		return out;
	}
	private static boolean looksLikeReversal(String payee) {
		return payee!=null&&reversalPayee.matcher(payee).find();
	}
	private static String reversalMerchant(String payee) {
		if(payee==null) return "";
		return reversalPayee.matcher(payee.toLowerCase(Locale.ROOT)).replaceAll(" ")
				.replaceAll("[^\\p{L}\\p{N}]+"," ").strip().replaceAll("\\s+"," ");
	}
	static List<Transaction> withoutMirroredDuplicates(List<Row> rows) {
		List<Transaction> out=new ArrayList<>(rows.size());
		for(Row r:MirrorDuplicates.remove(rows))
			out.add(r.txn());
		return out;
	}
	static int writeDuplicatePairs(List<Row> rows,Path output) {
		List<MirrorDuplicates.Pair<Row>> pairs=MirrorDuplicates.pairs(rows);
		List<String> lines=new ArrayList<>();
		lines.add("Date,Payee,Amount,Account 1,Account 1 Exclusion,Account 2,Account 2 Exclusion");
		for(MirrorDuplicates.Pair<Row> pair:pairs) {
			Row first=pair.first();
			Row second=pair.second();
			lines.add(String.join(",",first.date()==null?"":first.date().toString(),csvCell(first.payee()),
					String.format(Locale.US,"%.2f",first.amount()),csvCell(first.account()),csvCell(first.exclusion()),
					csvCell(second.account()),csvCell(second.exclusion())));
		}
		try {
			Path parent=output.toAbsolutePath().getParent();
			if(parent!=null) Files.createDirectories(parent);
			Files.writeString(output,String.join("\n",lines)+"\n",StandardCharsets.UTF_8);
		} catch(IOException e) {
			throw new UncheckedIOException("Could not write "+output,e);
		}
		System.out.printf(Locale.US,"Duplicate pairs: %d%n",pairs.size());
		System.out.println("Duplicate-pair report: "+output.toAbsolutePath());
		return pairs.size();
	}
	/** A parsed row plus its source account, used only for duplicate
	 * detection. */
	record Row(String account,Transaction txn,String exclusion) implements MirrorDuplicates.Candidate {
		boolean excluded() { return exclusion.equalsIgnoreCase("yes"); }
		@Override public LocalDate date() { return txn.date(); }
		@Override public String payee() { return txn.payee(); }
		@Override public String category() { return txn.category(); }
		@Override public double amount() { return txn.amount(); }
	}
	/** Narrows an unfiltered transaction list down to what the charts show:
	 * outflows become positive spending, recognized merchant credits become
	 * negative spending, and income/transfers and dates outside the report
	 * period are dropped. */
	static List<Transaction> toSpendingTransactions(List<Transaction> all,boolean includePartialMonth) {
		return toSpendingTransactions(all,startDate,includePartialMonth);
	}
	static List<Transaction> toSpendingTransactions(List<Transaction> all,LocalDate earliestDate,boolean includePartialMonth) {
		List<Transaction> out=new ArrayList<>();
		for(Transaction t:all) {
			String creditCategory=merchantCreditCategory(t);
			if(creditCategory!=null) {
				if(inReportPeriod(t,earliestDate,includePartialMonth))
					out.add(new Transaction(t.date(),creditCategory,t.payee(),t.note(),-t.amount()));
				continue;
			}
			if(t.amount()>=0) continue; // only outflows count as spending
			if(excludedCategories.contains(t.category())) continue;
			if(!inReportPeriod(t,earliestDate,includePartialMonth)) continue;
			out.add(new Transaction(t.date(),t.category(),t.payee(),t.note(),-t.amount()));
		}
		return out;
	}
	static List<Transaction> cashFlowTransactions(List<Transaction> all,List<Transaction> spending,boolean includePartialMonth) {
		return cashFlowTransactions(all,spending,startDate,includePartialMonth);
	}
	static List<Transaction> cashFlowTransactions(List<Transaction> all,List<Transaction> spending,LocalDate earliestDate,
			boolean includePartialMonth) {
		List<Transaction> out=new ArrayList<>();
		Map<YearMonth,Double> incomeByMonth=new LinkedHashMap<>();
		Map<YearMonth,Double> spendingByMonth=new LinkedHashMap<>();
		for(Transaction t:all) {
			if(t.amount()<=0||merchantCreditCategory(t)!=null||!isIncomeCategory(t.category())
					||!inReportPeriod(t,earliestDate,includePartialMonth)||t.date()==null)
				continue;
			out.add(new Transaction(t.date(),"Income",t.payee(),t.note(),t.amount()));
			incomeByMonth.merge(incomeMonth(t),t.amount(),Double::sum);
		}
		for(Transaction t:spending) {
			if(t.date()==null) continue;
			out.add(new Transaction(t.date(),"Spending",t.payee(),t.note(),t.amount()));
			spendingByMonth.merge(YearMonth.from(t.date()),t.amount(),Double::sum);
		}
		TreeSet<YearMonth> months=new TreeSet<>(incomeByMonth.keySet());
		months.addAll(spendingByMonth.keySet());
		for(YearMonth month:months) {
			double difference=incomeByMonth.getOrDefault(month,0.0)-spendingByMonth.getOrDefault(month,0.0);
			out.add(new Transaction(month.atDay(1),"Surplus / shortfall","Income minus spending","",difference));
		}
		return out;
	}
	private static boolean isIncomeCategory(String category) {
		return category.equals("Personal Income")||category.startsWith("Personal Income:");
	}
	private static String merchantCreditCategory(Transaction transaction) {
		if(transaction.amount()<=0||transaction.payee()==null) return null;
		String payee=transaction.payee().toLowerCase(Locale.ROOT);
		for(Map.Entry<String,String> merchant:merchantCreditCategories.entrySet())
			if(payee.contains(merchant.getKey())) return merchant.getValue();
		return null;
	}
	private static YearMonth incomeMonth(Transaction transaction) {
		YearMonth postedMonth=YearMonth.from(transaction.date());
		LocalDate nextMonth=postedMonth.plusMonths(1).atDay(1);
		if(transaction.payee().equalsIgnoreCase("St Tchrs Ret")&&ChronoUnit.DAYS.between(transaction.date(),nextMonth)<=3)
			return postedMonth.plusMonths(1);
		return postedMonth;
	}
	private static YearMonth cashFlowMonth(Transaction transaction) {
		return transaction.category().equals("Income")?incomeMonth(transaction):YearMonth.from(transaction.date());
	}
	private static boolean inReportPeriod(Transaction t,boolean includePartialMonth) {
		return inReportPeriod(t,startDate,includePartialMonth);
	}
	private static boolean inReportPeriod(Transaction t,LocalDate earliestDate,boolean includePartialMonth) {
		if(earliestDate!=null&&t.date()!=null&&t.date().isBefore(earliestDate)) return false;
		return includePartialMonth||t.date()==null||!YearMonth.from(t.date()).equals(YearMonth.now());
	}
	static LocalDate chartStartDate(ChartSelection selection) {
		if(selection.allHistory()) return null;
		YearMonth current=YearMonth.now();
		int monthsBefore=selection.includePartialMonth()?selection.months()-1:selection.months();
		return current.minusMonths(monthsBefore).atDay(1);
	}
	static List<Transaction> mainCategories(List<Transaction> transactions) {
		List<Transaction> out=new ArrayList<>(transactions.size());
		for(Transaction t:transactions) {
			int separator=t.category().indexOf(':');
			String category=separator<0?t.category():t.category().substring(0,separator).strip();
			out.add(new Transaction(t.date(),category,t.payee(),t.note(),t.amount()));
		}
		return out;
	}
	/** True if a transaction has no meaningful category assigned. */
	private static boolean isUncategorized(Transaction t) {
		String category=t.category()==null?"":t.category().strip();
		return category.isEmpty()||category.equalsIgnoreCase("Uncategorized")||category.equalsIgnoreCase("(Uncategorized)");
	}
	/** One uncategorized paper check: its date, check number, and paid-out
	 * amount. */
	record CheckEntry(LocalDate date,String checkNumber,double amount) {}
	/** Finds uncategorized paper checks in {@code all} -- every month, not just
	 * ones {@link #toSpendingTransactions} would keep, so a check written this
	 * month still shows up here in time to categorize it. */
	static List<CheckEntry> findUncategorizedChecks(List<Transaction> all) {
		List<CheckEntry> checks=new ArrayList<>();
		for(Transaction t:all) {
			if(!isUncategorized(t)||t.payee()==null) continue;
			Matcher m=checkPayee.matcher(t.payee().strip());
			if(!m.matches()) continue;
			if(t.amount()>=0) continue; // only paid-out checks
			checks.add(new CheckEntry(t.date(),m.group(1),-t.amount()));
		}
		// Undated checks (unparseable/missing date) still count; sort them
		// last.
		checks.sort(Comparator.comparing(CheckEntry::date,Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(CheckEntry::checkNumber));
		return checks;
	}
	/** Prints every uncategorized paper check to stdout, undated ones
	 * included. */
	static void printUncategorizedChecks(List<CheckEntry> checks) {
		if(checks.isEmpty()) {
			System.out.println("No uncategorized checks.");
			return;
		}
		System.out.printf(Locale.US,"%-12s %-10s %12s%n","Date","Check","Amount");
		double total=0;
		for(CheckEntry c:checks) {
			total+=c.amount();
			System.out.printf(Locale.US,"%-12s %-10s %,12.2f%n",c.date()==null?"(no date)":c.date(),c.checkNumber(),c.amount());
		}
		System.out.printf(Locale.US,"%-12s %-10s %,12.2f%n","","Total",total);
	}
	/** Writes the uncategorized-check list to a CSV report, creating parent
	 * directories as needed. */
	static void writeUncategorizedChecks(List<CheckEntry> checks,Path output) {
		List<String> lines=new ArrayList<>();
		lines.add("Date,Check Number,Amount");
		for(CheckEntry c:checks) {
			lines.add(String.format(Locale.US,"%s,%s,%.2f",c.date()==null?"":c.date(),c.checkNumber(),c.amount()));
		}
		try {
			Path parent=output.toAbsolutePath().getParent();
			if(parent!=null) Files.createDirectories(parent);
			Files.write(output,lines,StandardCharsets.UTF_8);
		} catch(IOException e) {
			throw new UncheckedIOException("Could not write "+output,e);
		}
	}
	/** Prints every uncategorized transaction that is not a paper check to
	 * stdout (paper checks are covered by {@link #findUncategorizedChecks}).
	 * Reads from the unfiltered list so the current month is included. */
	static void printUncategorized(List<Transaction> all) {
		List<Transaction> uncategorized=new ArrayList<>();
		for(Transaction t:all) {
			if(!isUncategorized(t)) continue;
			if(t.amount()>=0) continue; // only outflows
			if(t.payee()!=null&&checkPayee.matcher(t.payee().strip()).matches()) continue;
			uncategorized.add(t);
		}
		uncategorized.sort(Comparator.comparing(Transaction::date,Comparator.nullsLast(Comparator.naturalOrder())).reversed());
		if(uncategorized.isEmpty()) {
			System.out.println("No uncategorized transactions.");
			return;
		}
		System.out.printf(Locale.US,"%-12s %12s  %s%n","Date","Amount","Payee");
		double total=0;
		for(Transaction t:uncategorized) {
			double amount=-t.amount();
			total+=amount;
			System.out.printf(Locale.US,"%-12s %,12.2f  %s%n",t.date(),amount,t.payee());
		}
		System.out.printf(Locale.US,"%-12s %,12.2f%n","Total",total);
	}
	/** Finds conservative recurring-payment candidates. Payments are grouped by
	 * normalized payee and exact amount, then accepted only when at least 75%
	 * of their date gaps fit a common cadence. */
	static List<RecurringCandidate> findRecurringCandidates(List<Transaction> transactions) {
		Map<String,List<Transaction>> groups=new LinkedHashMap<>();
		for(Transaction t:transactions) {
			if(t.date()==null||t.payee()==null||t.payee().isBlank()) continue;
			String payeeKey=t.payee().strip().toUpperCase(Locale.ROOT).replaceAll("\\s+"," ");
			long cents=Math.round(t.amount()*100);
			groups.computeIfAbsent(payeeKey+"\u0000"+cents,_->new ArrayList<>()).add(t);
		}
		List<RecurringCandidate> out=new ArrayList<>();
		for(List<Transaction> group:groups.values()) {
			group.sort(Comparator.comparing(Transaction::date));
			String cadence=detectCadence(group);
			if(cadence==null) continue;
			TreeSet<String> categories=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
			boolean uncategorized=false;
			for(Transaction t:group) {
				categories.add(t.category());
				if(isUncategorized(t)) uncategorized=true;
			}
			String category=String.join(" / ",categories);
			String status=uncategorized?"UNCATEGORIZED":categories.size()>1?"MIXED":"OK";
			Transaction first=group.get(0);
			Transaction last=group.get(group.size()-1);
			double amount=first.amount();
			out.add(new RecurringCandidate(first.payee(),amount,cadence,group.size(),first.date(),last.date(),annualizedAmount(cadence,amount),category,
					status));
		}
		out.sort(Comparator.comparingDouble(RecurringCandidate::annualizedAmount).reversed().thenComparing(RecurringCandidate::payee));
		return out;
	}
	/** Returns a cadence name when enough gaps fit one supported interval. */
	private static String detectCadence(List<Transaction> group) {
		if(group.size()<2) return null;
		List<Long> gaps=new ArrayList<>();
		for(int i=1;i<group.size();i++) {
			long days=ChronoUnit.DAYS.between(group.get(i-1).date(),group.get(i).date());
			if(days>0) gaps.add(days);
		}
		if(gaps.isEmpty()) return null;
		String[] names= {"Weekly","Monthly","Every 2 months","Quarterly","Semiannual","Annual"};
		int[][] ranges= {{5,10},{24,38},{50,75},{76,110},{150,220},{300,430}};
		for(int i=0;i<names.length;i++) {
			if(!names[i].equals("Annual")&&group.size()<3) continue;
			int matching=0;
			for(long gap:gaps)
				if(gap>=ranges[i][0]&&gap<=ranges[i][1]) matching++;
			int needed=(int)Math.ceil(gaps.size()*0.75);
			if(matching>=needed) return names[i];
		}
		return null;
	}
	private static double annualizedAmount(String cadence,double amount) {
		return amount*switch(cadence) {
			case "Weekly" -> 52;
			case "Monthly" -> 12;
			case "Every 2 months" -> 6;
			case "Quarterly" -> 4;
			case "Semiannual" -> 2;
			default -> 1;
		};
	}
	/** Writes recurring candidates to a CSV report. */
	static void writeRecurringCandidates(List<RecurringCandidate> candidates,Path output) {
		List<String> lines=new ArrayList<>();
		lines.add("Payee,Amount,Cadence,Occurrences,First Date,Last Date,"+"Annualized Amount,Category,Status");
		for(RecurringCandidate c:candidates) {
			lines.add(String.join(",",csvCell(c.payee()),String.format(Locale.US,"%.2f",c.amount()),csvCell(c.cadence()),Integer.toString(c.occurrences()),
					c.firstDate().toString(),c.lastDate().toString(),String.format(Locale.US,"%.2f",c.annualizedAmount()),csvCell(c.category()),
					csvCell(c.status())));
		}
		try {
			Path parent=output.toAbsolutePath().getParent();
			if(parent!=null) Files.createDirectories(parent);
			Files.write(output,lines,StandardCharsets.UTF_8);
		} catch(IOException e) {
			throw new UncheckedIOException("Could not write "+output,e);
		}
	}
	private static String csvCell(String value) {
		String s=value==null?"":value;
		return (s.contains(",")||s.contains("\"")||s.contains("\n"))?"\""+s.replace("\"","\"\"")+"\"":s;
	}
	/** Aggregates transactions into per-category totals, sorted largest
	 * first. */
	static List<CategoryTotal> categoryTotals(List<Transaction> transactions) {
		Map<String,Double> totals=new LinkedHashMap<>();
		for(Transaction t:transactions)
			totals.merge(t.category(),t.amount(),Double::sum);
		List<CategoryTotal> out=new ArrayList<>();
		totals.forEach((k,v)->out.add(new CategoryTotal(k,v)));
		out.sort(Comparator.comparingDouble(CategoryTotal::total).reversed());
		return out;
	}
	/** Monthly average, population standard deviation, and relative standard
	 * deviation for each category. Every month present in the data is included;
	 * months with no spending in a category count as 0. Results are sorted by
	 * dollar standard deviation, largest first. */
	static List<CategoryDeviation> categoryMonthlyDeviations(List<Transaction> transactions) {
		TreeSet<YearMonth> monthSet=new TreeSet<>();
		for(Transaction t:transactions)
			if(t.date()!=null) monthSet.add(YearMonth.from(t.date()));
		List<YearMonth> months=new ArrayList<>(monthSet);
		int n=months.size();
		if(n==0) return List.of();
		Map<YearMonth,Integer> idx=new LinkedHashMap<>();
		for(int i=0;i<n;i++)
			idx.put(months.get(i),i);
		Map<String,double[]> byCat=new LinkedHashMap<>();
		for(Transaction t:transactions) {
			if(t.date()==null) continue;
			byCat.computeIfAbsent(t.category(),_->new double[n])[idx.get(YearMonth.from(t.date()))]+=t.amount();
		}
		List<CategoryDeviation> out=new ArrayList<>();
		byCat.forEach((cat,a)-> {
			double mean=0;
			for(double v:a)
				mean+=v;
			mean/=n;
			double var=0;
			double maxDeviation=0;
			double maxSpending=0;
			for(double v:a) {
				double deviation=Math.abs(v-mean);
				var+=deviation*deviation;
				maxDeviation=Math.max(maxDeviation,deviation);
				maxSpending=Math.max(maxSpending,v);
			}
			double standardDeviation=Math.sqrt(var/n);
			double percentage=mean==0?0:standardDeviation/mean;
			out.add(new CategoryDeviation(cat,mean,standardDeviation,maxDeviation,maxSpending,percentage));
		});
		out.sort(Comparator.comparingDouble(CategoryDeviation::standardDeviation).reversed());
		return out;
	}
	/** Writes the standard-deviation table to a CSV report. */
	static void writeStandardDeviations(List<CategoryDeviation> deviations,Path output) {
		List<String> lines=new ArrayList<>();
		lines.add("Category,Monthly Average,Standard Deviation,Max Deviation,Max Spending,Percentage of Average");
		for(CategoryDeviation d:deviations)
			lines.add(String.join(",",csvCell(d.category()),String.format(Locale.US,"%.2f",d.average()),
					String.format(Locale.US,"%.2f",d.standardDeviation()),String.format(Locale.US,"%.2f",d.maxDeviation()),
					String.format(Locale.US,"%.2f",d.maxSpending()),String.format(Locale.US,"%.2f%%",d.percentage()*100)));
		try {
			Path parent=output.toAbsolutePath().getParent();
			if(parent!=null) Files.createDirectories(parent);
			Files.write(output,lines,StandardCharsets.UTF_8);
		} catch(IOException e) {
			throw new UncheckedIOException("Could not write "+output,e);
		}
	}
	/** Retained for callers that only need the dollar standard deviation. */
	static List<CategoryTotal> categoryMonthlyStdDevs(List<Transaction> transactions) {
		List<CategoryTotal> out=new ArrayList<>();
		for(CategoryDeviation d:categoryMonthlyDeviations(transactions))
			out.add(new CategoryTotal(d.category(),d.standardDeviation()));
		return out;
	}
	/** Parses a date in a variety of common formats; null if unparseable. */
	static LocalDate parseDate(String s) {
		String t=s.strip();
		if(t.length()>=2&&t.startsWith("\"")&&t.endsWith("\"")) {
			t=t.substring(1,t.length()-1).strip(); // strip stray quotes
		}
		if(t.isEmpty()) return null;
		try {
			return LocalDate.parse(t); // ISO-8601 yyyy-MM-dd
		} catch(Exception ignore) { /* fall through */ }
		for(String pat:datePatterns) {
			try {
				return LocalDate.parse(t,DateTimeFormatter.ofPattern(pat,Locale.US));
			} catch(Exception ignore) { /* try next */ }
		}
		return null;
	}
	/** Case-insensitive header lookup that tolerates surrounding whitespace. */
	private static int indexOfHeader(List<String> header,String name) {
		for(int i=0;i<header.size();i++) {
			if(header.get(i).strip().equalsIgnoreCase(name)) return i;
		}
		return -1;
	}
	/** Parses a dollar amount, tolerating $, commas, and parenthesized
	 * negatives. */
	static double parseAmount(String s) {
		String t=s.strip();
		if(t.isEmpty()) return 0;
		boolean negative=false;
		if(t.startsWith("(")&&t.endsWith(")")) { // (12.34) == -12.34
			negative=true;
			t=t.substring(1,t.length()-1);
		}
		t=t.replace("$","").replace(",","").strip();
		if(t.startsWith("-")) {
			negative=true;
			t=t.substring(1);
		}
		if(t.isEmpty()) return 0;
		try {
			double v=Double.parseDouble(t);
			return negative?-v:v;
		} catch(NumberFormatException e) {
			return 0;
		}
	}
	/** Minimal RFC-4180 CSV line parser: handles quotes and escaped ""
	 * quotes. */
	static List<String> parseCsvLine(String line) {
		List<String> fields=new ArrayList<>();
		StringBuilder cur=new StringBuilder();
		boolean inQuotes=false;
		for(int i=0;i<line.length();i++) {
			char c=line.charAt(i);
			if(inQuotes) {
				if(c=='"') {
					if(i+1<line.length()&&line.charAt(i+1)=='"') {
						cur.append('"');
						i++;
					} else {
						inQuotes=false;
					}
				} else {
					cur.append(c);
				}
			} else if(c=='"') {
				inQuotes=true;
			} else if(c==',') {
				fields.add(cur.toString());
				cur.setLength(0);
			} else {
				cur.append(c);
			}
		}
		fields.add(cur.toString());
		return fields;
	}
	// ---- UI -------------------------------------------------------------
	private static Path chooseFile() {
		JFileChooser fc=new JFileChooser(Path.of("").toAbsolutePath().toFile());
		fc.setDialogTitle("Open Simplifi CSV export");
		fc.setFileFilter(new FileNameExtensionFilter("CSV files","csv"));
		int r=fc.showOpenDialog(null);
		return (r==JFileChooser.APPROVE_OPTION)?fc.getSelectedFile().toPath():null;
	}
	private static void showCharts(String title,List<Transaction> all,Options options) {
		JFrame frame=new JFrame("Spending - "+title);
		frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
		Set<RemovedSeries> removed=new LinkedHashSet<>();
		Map<String,TimeSeriesPanel> linePanels=new LinkedHashMap<>();
		JTabbedPane tabs=new JTabbedPane();
		JToggleButton subcategories=new JToggleButton();
		subcategories.setSelected(!options.mainCategoriesOnly());
		JToggleButton allHistory=new JToggleButton();
		allHistory.setSelected(false);
		JSpinner months=new JSpinner(new SpinnerNumberModel(defaultChartMonths,1,120,1));
		JToggleButton partialMonth=new JToggleButton();
		partialMonth.setSelected(false);
		boolean[] firstBuild= {true};
		Runnable redraw=()-> {
			ChartSelection selection=new ChartSelection(subcategories.isSelected(),allHistory.isSelected(),
					(Integer)months.getValue(),partialMonth.isSelected());
			setToggleText(subcategories,"Subcategories");
			setToggleText(allHistory,"All history");
			setToggleText(partialMonth,"Partial month");
			months.setEnabled(!selection.allHistory());
			rebuildCharts(tabs,all,selection,removed,linePanels,firstBuild[0]);
			firstBuild[0]=false;
		};
		subcategories.addActionListener(_-> {
			removed.clear();
			redraw.run();
		});
		allHistory.addActionListener(_->redraw.run());
		partialMonth.addActionListener(_->redraw.run());
		months.addChangeListener(_->redraw.run());
		redraw.run();
		JButton resume=new JButton("Resume where I left off");
		resume.addActionListener(_-> {
			for(RemovedSeries item:loadRemovedCategories(removedCategoriesFile)) {
				if(item.pane().equals("*")) {
					for(TimeSeriesPanel panel:linePanels.values())
						panel.removeCategory(item.category());
				} else {
					TimeSeriesPanel panel=linePanels.get(item.pane());
					if(panel!=null) panel.removeCategory(item.category());
				}
			}
		});
		JPanel toolbar=new JPanel(new FlowLayout(FlowLayout.LEFT));
		toolbar.add(subcategories);
		toolbar.add(allHistory);
		toolbar.add(new JLabel("Months:"));
		toolbar.add(months);
		toolbar.add(partialMonth);
		toolbar.add(resume);
		Font controlFont=new Font(Font.SANS_SERIF,Font.PLAIN,16);
		for(Component component:toolbar.getComponents())
			component.setFont(controlFont);
		months.setPreferredSize(new Dimension(72,32));
		frame.add(toolbar,BorderLayout.NORTH);
		Runtime.getRuntime().addShutdownHook(new Thread(()->saveRemovedCategories(removed,removedCategoriesFile)));
		frame.add(tabs,BorderLayout.CENTER);
		Rectangle scr=java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
		frame.setSize(Math.min(1100,scr.width),Math.min(850,scr.height));
		frame.setLocationRelativeTo(null);
		frame.setVisible(true);
		TimeSeriesPanel.closeAfter(frame,5);
	}
	private static void setToggleText(JToggleButton toggle,String label) {
		toggle.setText(label+" "+(toggle.isSelected()?"ON":"OFF"));
	}
	private static void rebuildCharts(JTabbedPane tabs,List<Transaction> all,ChartSelection selection,
			Set<RemovedSeries> removed,Map<String,TimeSeriesPanel> linePanels,boolean printReasons) {
		LocalDate earliestDate=chartStartDate(selection);
		List<Transaction> detailedSpending=toSpendingTransactions(all,earliestDate,selection.includePartialMonth());
		List<Transaction> transactions=selection.subcategories()?detailedSpending:mainCategories(detailedSpending);
		List<Transaction> cashFlow=cashFlowTransactions(all,detailedSpending,earliestDate,selection.includePartialMonth());
		List<CategoryTotal> totals=categoryTotals(transactions);
		int selectedTab=tabs.getSelectedIndex();
		tabs.removeAll();
		linePanels.clear();
		tabs.addTab("By Category",new JScrollPane(new BarChartPanel(totals)));
		tabs.addTab("Over Time",track("Over Time",new TimeSeriesPanel(transactions,totals),removed,linePanels));
		tabs.addTab("Income & Spending",track("Income & Spending",new TimeSeriesPanel(cashFlow,
				List.of(new CategoryTotal("Income",0),new CategoryTotal("Spending",0),new CategoryTotal("Surplus / shortfall",0)),false,
				SpendingPlot::cashFlowMonth,true),removed,linePanels));
		List<CategoryDeviation> deviations=categoryMonthlyDeviations(transactions);
		// Two deviation panes: after dropping excluded prefixes and categories
		// below either noise floor, classify each survivor independently.
		Set<String> highDeviation=new HashSet<>();
		Set<String> lowDeviation=new HashSet<>();
		Set<String> omittedDeviation=new HashSet<>();
		Map<String,String> bucketOf=new HashMap<>();
		for(CategoryDeviation d:deviations) {
			String bucket;
			String why;
			if(useDeviationExclusions&&isDeviationExcluded(d.category())) {
				bucket="omitted";
				why="excluded category";
			}
			else if(d.average()<omittedMaxAverage) {
				if(d.maxSpending()>omittedSpikeMax) {
					bucket="high";
					why="small average $"+String.format(Locale.US,"%.2f",d.average())+" but spiked to $"
							+String.format(Locale.US,"%.2f",d.maxSpending())+" -- too big to bury in Omitted";
				}
				else {
					bucket="omitted";
					why="average $"+String.format(Locale.US,"%.2f",d.average())+" below $"+omittedMaxAverage+" floor";
				}
			}
			else if(d.percentage()<deviationMinPercentage) {
				bucket="omitted";
				why="relative std dev "+String.format(Locale.US,"%.1f",d.percentage()*100)+"% below "
						+String.format(Locale.US,"%.0f",deviationMinPercentage*100)+"% floor";
			}
			else if(d.standardDeviation()<deviationMinStddev&&d.maxDeviation()<highDeviationMinMax) {
				// Genuinely flat/steady -- decided before any magnitude check gets
				// a chance to promote a big-but-steady category to High.
				bucket="low";
				why="steady: std dev $"+String.format(Locale.US,"%.2f",d.standardDeviation())+", max deviation $"
						+String.format(Locale.US,"%.2f",d.maxDeviation());
			}
			else if(d.standardDeviation()>=highDeviationMinStddev||d.maxDeviation()>=highDeviationMinMax
					||d.percentage()>=highDeviationMinPercentage) {
				bucket="high";
				why="std dev $"+String.format(Locale.US,"%.2f",d.standardDeviation())+", max deviation $"
						+String.format(Locale.US,"%.2f",d.maxDeviation())+", "+String.format(Locale.US,"%.0f",d.percentage()*100)+"% of average";
			}
			else {
				bucket="low";
				why="below High thresholds";
			}
			switch(bucket) {
				case "high" -> highDeviation.add(d.category());
				case "low" -> lowDeviation.add(d.category());
				default -> omittedDeviation.add(d.category());
			}
			bucketOf.put(d.category(),bucket);
			if(printReasons)
				System.out.printf(Locale.US,"%-9s %-30s %s%n",bucket,d.category(),why);
		}
		tabs.addTab("Std Dev",new StdDevPanel(deviations,bucketOf));
		tabs.addTab("High Deviation",track("High Deviation",deviationPanel(transactions,highDeviation),removed,linePanels));
		tabs.addTab("High Spending",track("High Spending",spendingPanel(transactions,highDeviation),removed,linePanels));
		tabs.addTab("Low Deviation",track("Low Deviation",deviationPanel(transactions,lowDeviation),removed,linePanels));
		tabs.addTab("Low Spending",track("Low Spending",spendingPanel(transactions,lowDeviation),removed,linePanels));
		tabs.addTab("Omitted Deviation",track("Omitted Deviation",deviationPanel(transactions,omittedDeviation),removed,linePanels));
		tabs.addTab("Omitted Spending",track("Omitted Spending",spendingPanel(transactions,omittedDeviation),removed,linePanels));
		// Fifth pane: total monthly spending as one series, plotted as its
		// dollar deviation from the overall monthly mean.
		List<Transaction> totalTxns=new ArrayList<>();
		double grand=0;
		for(Transaction t:transactions) {
			totalTxns.add(new Transaction(t.date(),"Total",t.payee(),t.note(),t.amount()));
			grand+=t.amount();
		}
		tabs.addTab("Total Deviation",track("Total Deviation",
				new TimeSeriesPanel(totalTxns,List.of(new CategoryTotal("Total",grand)),true),removed,linePanels));
		for(RemovedSeries item:new ArrayList<>(removed)) {
			if(item.pane().equals("*")) {
				for(TimeSeriesPanel panel:linePanels.values())
					panel.removeCategory(item.category());
			} else {
				TimeSeriesPanel panel=linePanels.get(item.pane());
				if(panel!=null) panel.removeCategory(item.category());
			}
		}
		if(selectedTab>=0)
			tabs.setSelectedIndex(Math.min(selectedTab,tabs.getTabCount()-1));
	}
	/** Builds a deviation-from-mean chart limited to the given categories. */
	private static TimeSeriesPanel deviationPanel(List<Transaction> transactions,Set<String> keep) {
		List<Transaction> devTxns=new ArrayList<>();
		for(Transaction t:transactions)
			if(keep.contains(t.category())) devTxns.add(t);
		return new TimeSeriesPanel(devTxns,categoryTotals(devTxns),true);
	}
	/** Builds an actual-spending chart limited to the given categories. */
	private static TimeSeriesPanel spendingPanel(List<Transaction> transactions,Set<String> keep) {
		List<Transaction> spendingTxns=new ArrayList<>();
		for(Transaction t:transactions)
			if(keep.contains(t.category())) spendingTxns.add(t);
		return new TimeSeriesPanel(spendingTxns,categoryTotals(spendingTxns));
	}
	/** Wires a line panel to the removed-series set and pane registry. */
	private static TimeSeriesPanel track(String pane,TimeSeriesPanel panel,Set<RemovedSeries> removed,
			Map<String,TimeSeriesPanel> registry) {
		panel.setRemovedSink(pane,removed);
		registry.put(pane,panel);
		return panel;
	}
	/** Writes the removed pane/category pairs to a properties file. */
	private static void saveRemovedCategories(Set<RemovedSeries> removed,Path file) {
		Properties p=new Properties();
		int i=0;
		for(RemovedSeries item:removed)
			p.setProperty("removed."+(i++),item.pane()+"\t"+item.category());
		try(var out=Files.newOutputStream(file)) {
			p.store(out,"Categories removed from the charts");
		} catch(IOException e) {
			System.err.println("Could not save "+file+": "+e.getMessage());
		}
	}
	/** Reads back the removed categories saved by
	 * {@link #saveRemovedCategories}. */
	private static List<RemovedSeries> loadRemovedCategories(Path file) {
		List<RemovedSeries> out=new ArrayList<>();
		if(!Files.exists(file)) return out;
		Properties p=new Properties();
		try(var in=Files.newInputStream(file)) {
			p.load(in);
		} catch(IOException e) {
			System.err.println("Could not read "+file+": "+e.getMessage());
			return out;
		}
		p.stringPropertyNames().stream().filter(k->k.startsWith("removed."))
				.sorted(Comparator.comparingInt(k->Integer.parseInt(k.substring("removed.".length())))).forEach(k-> {
					String value=p.getProperty(k);
					int separator=value.indexOf('\t');
					out.add(separator<0?new RemovedSeries("*",value):new RemovedSeries(value.substring(0,separator),value.substring(separator+1)));
				});
		return out;
	}
	private static Color seriesColor(int i) {
		float hue=(i*0.61803399f)%1f; // golden-ratio hue spread
		return Color.getHSBColor(hue,0.60f,0.80f);
	}
	/** Horizontal bar chart drawn with Java2D. */
	@SuppressWarnings("serial") static final class BarChartPanel extends JPanel {
		private final List<CategoryTotal> data;
		private final double max;
		private final NumberFormat money=NumberFormat.getCurrencyInstance(Locale.US);
		BarChartPanel(List<CategoryTotal> data) {
			this.data=data;
			this.max=data.stream().mapToDouble(CategoryTotal::total).max().orElse(1);
			setBackground(Color.WHITE);
			setPreferredSize(new Dimension(900,60+data.size()*34));
		}
		@Override protected void paintComponent(Graphics g0) {
			super.paintComponent(g0);
			Graphics2D g=(Graphics2D)g0;
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			int w=getWidth(),h=getHeight();
			int top=20,bottom=20;
			int labelW=220; // room for category names on the left
			int valueW=110; // room for dollar amounts on the right
			int barX=labelW+10;
			int barMaxW=Math.max(50,w-barX-valueW-20);
			int rowH=Math.max(18,(h-top-bottom)/Math.max(1,data.size()));
			int barH=Math.min(24,rowH-8);
			Font base=getFont().deriveFont(12f);
			g.setFont(base);
			for(int i=0;i<data.size();i++) {
				CategoryTotal ct=data.get(i);
				int y=top+i*rowH;
				int barW=(int)Math.round(barMaxW*(ct.total()/max));
				g.setColor(colorFor(i));
				g.fillRoundRect(barX,y,Math.max(1,barW),barH,6,6);
				// category label (right-aligned into the left gutter)
				g.setColor(Color.DARK_GRAY);
				drawRightAligned(g,ct.category(),labelW,y+barH-4);
				// value label to the right of the bar
				String val=money.format(ct.total());
				g.drawString(val,barX+barW+8,y+barH-4);
			}
			// baseline
			g.setColor(new Color(0xCC,0xCC,0xCC));
			g.setStroke(new BasicStroke(1f));
			g.drawLine(barX,top-4,barX,top+data.size()*rowH);
		}
		private static void drawRightAligned(Graphics2D g,String s,int rightEdge,int y) {
			Rectangle2D b=g.getFontMetrics().getStringBounds(s,g);
			int x=(int)(rightEdge-b.getWidth());
			g.drawString(s,Math.max(4,x),y);
		}
		private static Color colorFor(int i) {
			return seriesColor(i);
		}
	}
	/** Multi-line chart of monthly spending, one line per category. Categories
	 * beyond the top {@link #maxSeries} (by total) are combined into "Other".
	 * Transactions with an unparseable/missing date are skipped here. */
	@SuppressWarnings("serial") static final class TimeSeriesPanel extends JPanel {
		/** Closes {@code window} after {@code minutes} of inactivity. Any
		 * keyboard or mouse activity anywhere in the app restarts the
		 * countdown. */
		static Timer closeAfter(Window window,int minutes) {
			if(minutes<=0) throw new IllegalArgumentException("minutes must be positive");
			int delayMillis=Math.multiplyExact(minutes,60_000);
			Timer timer=new Timer(delayMillis,_->window.dispose());
			timer.setRepeats(false);
			// Reset the countdown on any key press / mouse move / click /
			// wheel.
			long mask=AWTEvent.KEY_EVENT_MASK|AWTEvent.MOUSE_EVENT_MASK|AWTEvent.MOUSE_MOTION_EVENT_MASK|AWTEvent.MOUSE_WHEEL_EVENT_MASK;
			AWTEventListener idleReset=_->timer.restart();
			Toolkit toolkit=Toolkit.getDefaultToolkit();
			toolkit.addAWTEventListener(idleReset,mask);
			// A toolkit listener is global, so release it with the window.
			window.addWindowListener(new WindowAdapter() {
				@Override public void windowClosed(WindowEvent event) {
					timer.stop();
					toolkit.removeAWTEventListener(idleReset);
				}
			});
			timer.start();
			return timer;
		}
		TimeSeriesPanel(List<Transaction> txns,List<CategoryTotal> totals) {
			this(txns,totals,false);
		}
		TimeSeriesPanel(List<Transaction> txns,List<CategoryTotal> totals,boolean deviation) {
			this(txns,totals,deviation,t->YearMonth.from(t.date()),true);
		}
		TimeSeriesPanel(List<Transaction> txns,List<CategoryTotal> totals,boolean deviation,
				java.util.function.Function<Transaction,YearMonth> monthOf,boolean regressionLines) {
			this.deviation=deviation;
			this.monthOf=monthOf;
			this.regressionLines=regressionLines;
			// Which categories get their own line; everything else -> "Other".
			List<String> top=new ArrayList<>();
			for(int i=0;i<totals.size()&&i<maxSeries;i++) {
				top.add(totals.get(i).category());
			}
			boolean hasOther=totals.size()>maxSeries;
			TreeSet<YearMonth> monthSet=new TreeSet<>();
			for(Transaction t:txns) {
				if(t.date()!=null) monthSet.add(monthOf.apply(t));
			}
			this.months=new ArrayList<>(monthSet);
			Map<String,Integer> idx=new LinkedHashMap<>();
			for(int i=0;i<months.size();i++)
				idx.put(months.get(i).toString(),i);
			this.series=new ArrayList<>(top);
			if(hasOther) series.add("Other");
			this.values=new LinkedHashMap<>();
			for(String s:series)
				values.put(s,new double[months.size()]);
			for(Transaction t:txns) {
				if(t.date()==null) continue;
				String key=top.contains(t.category())?t.category():(hasOther?"Other":t.category());
				double[] arr=values.get(key);
				if(arr==null) continue;
				arr[idx.get(monthOf.apply(t).toString())]+=t.amount();
			}
			// In deviation mode each series is re-expressed as (month - its
			// mean).
			if(deviation) {
				for(double[] arr:values.values()) {
					double mean=0;
					for(double v:arr)
						mean+=v;
					mean/=arr.length;
					for(int i=0;i<arr.length;i++)
						arr[i]-=mean;
				}
			}
			recomputeRange();
			this.txns=txns;
			this.hasOther=series.contains("Other");
			this.topSet=new HashSet<>(series);
			this.topSet.remove("Other");
			setBackground(Color.WHITE);
			setPreferredSize(new Dimension(960,520));
			addMouseListener(new MouseAdapter() {
				@Override public void mousePressed(MouseEvent e) {
					for(int i=0;i<legendHit.size();i++) {
						if(!legendHit.get(i).contains(e.getPoint())) continue;
						if(SwingUtilities.isRightMouseButton(e)) {
							removeSeries(i); // right-click a legend label: hide
												// it
						} else {
							selSeries=(selSeries==i)?-1:i;
							selMonth=-1; // clear any point drill-down
							pressing=(selSeries>=0);
							recomputeRange();
							repaint();
						}
						return;
					}
					if(!SwingUtilities.isRightMouseButton(e)) {
						pickPoint(e.getX(),e.getY()); // otherwise treat as a
														// point click
					}
				}
				@Override public void mouseReleased(MouseEvent e) {
					if(pressing) {
						pressing=false;
						repaint();
					}
				}
			});
		}
		/** Records every category removed from this pane. */
		void setRemovedSink(String pane,Set<RemovedSeries> sink) {
			this.pane=pane;
			this.removedSink=sink;
		}
		/** Removes a category by name (used by the Resume button); no-op if
		 * absent. */
		void removeCategory(String category) {
			int i=series.indexOf(category);
			if(i>=0) removeSeries(i);
		}
		/** Removes one category's line from this chart (right-click on its
		 * legend). */
		private void removeSeries(int i) {
			if(i<0||i>=series.size()) return;
			String removed=series.remove(i);
			values.remove(removed);
			if(removedSink!=null) removedSink.add(new RemovedSeries(pane,removed));
			if(selSeries==i) selSeries=-1;
			else if(selSeries>i) selSeries--;
			selMonth=-1;
			recomputeRange(); // rescale the y-axis to the remaining lines
			repaint();
		}
		/** Recomputes the {@link #max}/{@link #min} data range over the current
		 * series. */
		private void recomputeRange() {
			double hi=0,lo=0;
			for(Map.Entry<String,double[]> entry:values.entrySet()) {
				double[] arr=entry.getValue();
				for(double v:arr) {
					hi=Math.max(hi,v);
					lo=Math.min(lo,v);
				}
				if(hasRegression(entry.getKey())) {
					double[] trend=regressionEndpoints(arr);
					if(trend!=null) {
						hi=Math.max(hi,Math.max(trend[0],trend[1]));
						lo=Math.min(lo,Math.min(trend[0],trend[1]));
					}
				}
			}
			this.max=(hi==0)?1:hi;
			this.min=lo;
		}
		private boolean hasRegression(String seriesName) {
			return regressionLines&&selSeries>=0&&series.get(selSeries).equals(seriesName)&&!seriesName.equals("Income");
		}
		private static double[] regressionEndpoints(double[] values) {
			if(values.length<2) return null;
			double xMean=(values.length-1)/2.0;
			double yMean=0;
			for(double value:values)
				yMean+=value;
			yMean/=values.length;
			double numerator=0,denominator=0;
			for(int i=0;i<values.length;i++) {
				double x=i-xMean;
				numerator+=x*(values[i]-yMean);
				denominator+=x*x;
			}
			double slope=numerator/denominator;
			return new double[] {yMean-slope*xMean,yMean+slope*(values.length-1-xMean)};
		}
		/** Selects the plotted point nearest the click and lists its
		 * transactions. */
		private void pickPoint(int mx,int my) {
			if(ptX==null) return;
			int bestS=-1,bestI=-1,bestD=12*12; // accept within ~12px
			for(int s=0;s<ptX.length;s++) {
				for(int i=0;i<ptX[s].length;i++) {
					int dx=mx-ptX[s][i],dy=my-ptY[s][i];
					int d=dx*dx+dy*dy;
					if(d<=bestD) {
						bestD=d;
						bestS=s;
						bestI=i;
					}
				}
			}
			if(bestS<0) return;
			selSeries=bestS;
			selMonth=bestI;
			recomputeRange();
			repaint();
			showTransactions(bestS,bestI);
		}
		/** Pops the transactions behind the selected (series, month) point. */
		private void showTransactions(int s,int i) {
			String name=series.get(s);
			YearMonth ym=months.get(i);
			List<Transaction> hits=new ArrayList<>();
			for(Transaction t:txns) {
				if(t.date()==null||!monthOf.apply(t).equals(ym)) continue;
				String key=topSet.contains(t.category())?t.category():(hasOther?"Other":t.category());
				if(key.equals(name)) hits.add(t);
			}
			hits.sort(Comparator.comparing(Transaction::date));
			DateTimeFormatter df=DateTimeFormatter.ofPattern("MMM d",Locale.US);
			Object[][] rows=new Object[hits.size()][5];
			double total=0;
			for(int row=0;row<hits.size();row++) {
				Transaction t=hits.get(row);
				total+=t.amount();
				rows[row][0]=t.date();
				rows[row][1]=t.amount();
				rows[row][2]=t.category();
				rows[row][3]=t.payee();
				rows[row][4]=t.note().replaceAll("\\R+"," ").strip();
			}
			String header=String.format(Locale.US,"%s  -  %s   (%d txns, %s)",name,ym.format(xFmt),hits.size(),money.format(total));
			DefaultTableModel model=new DefaultTableModel(rows,new Object[] {"Date","Amount","Category","Payee","Note"}) {
				@Override public boolean isCellEditable(int row,int column) {
					return false;
				}
				@Override public Class<?> getColumnClass(int column) {
					return column==0?LocalDate.class:column==1?Double.class:String.class;
				}
			};
			JTable table=new JTable(model);
			table.setAutoCreateRowSorter(true);
			table.setCellSelectionEnabled(true);
			table.setFont(new Font(Font.SANS_SERIF,Font.PLAIN,17));
			table.setRowHeight(28);
			table.setToolTipText("Select cells and press Ctrl+C to copy");
			table.getTableHeader().setFont(new Font(Font.SANS_SERIF,Font.BOLD,17));
			table.getTableHeader().setReorderingAllowed(false);
			table.getColumnModel().getColumn(0).setCellRenderer(new DefaultTableCellRenderer() {
				@Override protected void setValue(Object value) {
					setText(value instanceof LocalDate date?date.format(df):"");
				}
			});
			DefaultTableCellRenderer amountRenderer=new DefaultTableCellRenderer() {
				@Override protected void setValue(Object value) {
					setText(value instanceof Number number?money.format(number.doubleValue()):"");
				}
			};
			amountRenderer.setHorizontalAlignment(SwingConstants.RIGHT);
			table.getColumnModel().getColumn(1).setCellRenderer(amountRenderer);
			table.getColumnModel().getColumn(0).setPreferredWidth(80);
			table.getColumnModel().getColumn(1).setPreferredWidth(95);
			table.getColumnModel().getColumn(2).setPreferredWidth(170);
			table.getColumnModel().getColumn(3).setPreferredWidth(230);
			table.getColumnModel().getColumn(4).setPreferredWidth(260);
			JScrollPane scroll=new JScrollPane(table);
			scroll.setPreferredSize(new Dimension(900,Math.min(600,Math.max(170,table.getRowHeight()*(hits.size()+2)))));
			JTextField summary=new JTextField(header);
			summary.setEditable(false);
			summary.setFont(new Font(Font.SANS_SERIF,Font.PLAIN,17));
			JPanel content=new JPanel(new BorderLayout(0,6));
			content.add(summary,BorderLayout.NORTH);
			content.add(scroll,BorderLayout.CENTER);
			JOptionPane.showMessageDialog(this,content,"Transactions",JOptionPane.PLAIN_MESSAGE);
		}
		/** A washed-out version of a series color, for the non-selected
		 * lines. */
		private static Color fade(Color c) {
			return new Color(c.getRed(),c.getGreen(),c.getBlue(),45);
		}
		/** A "nice" 1 / 2 / 5 x 10^k tick step giving roughly five gridlines
		 * over {@code range}. */
		private static double niceStep(double range) {
			if(range<=0) return 1;
			double raw=range/5.0;
			double pow=Math.pow(10,Math.floor(Math.log10(raw)));
			double f=raw/pow;
			double nice=(f<=1)?1:(f<=2)?2:(f<=5)?5:10;
			return nice*pow;
		}
		@Override protected void paintComponent(Graphics g0) {
			super.paintComponent(g0);
			Graphics2D g=(Graphics2D)g0;
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			g.setFont(getFont().deriveFont(11f));
			int w=getWidth(),h=getHeight();
			int left=70,right=180,top=20,bottom=50;
			int plotW=w-left-right;
			int plotH=h-top-bottom;
			if(months.isEmpty()) {
				g.setColor(Color.GRAY);
				g.drawString("No dated transactions to plot.",left,top+20);
				return;
			}
			// Fit the y axis to the data with a small border. Positive-only charts
			// keep zero as their baseline; charts with negative values pad both ends.
			double dataRange=Math.max(1,max-min);
			double padding=dataRange*0.05;
			double axisMin=(deviation||min<0)?min-padding:0;
			double axisMax=max+padding;
			if(axisMax<=axisMin) axisMax=axisMin+1;
			double step=niceStep(axisMax-axisMin);
			int loTick,hiTick;
			loTick=(int)Math.ceil(axisMin/step);
			hiTick=(int)Math.floor(axisMax/step);
			double span=axisMax-axisMin;
			java.util.function.DoubleUnaryOperator yAt=v->top+plotH-(int)Math.round(plotH*((v-axisMin)/span));
			for(int t=loTick;t<=hiTick;t++) {
				double val=t*step;
				int y=(int)yAt.applyAsDouble(val);
				g.setColor(val==0?new Color(0xCC,0xCC,0xCC):new Color(0xEE,0xEE,0xEE));
				g.drawLine(left,y,left+plotW,y);
				g.setColor(Color.GRAY);
				String lab=String.format(Locale.US,"$%,d",(long)val);
				drawRightAligned(g,lab,left-6,y+4);
			}
			// axes (the horizontal one sits on the zero line)
			int yZero=(int)yAt.applyAsDouble(0);
			g.setColor(new Color(0xAA,0xAA,0xAA));
			g.drawLine(left,top,left,top+plotH);
			g.drawLine(left,yZero,left+plotW,yZero);
			// x positions (one slot per month)
			int n=months.size();
			java.util.function.IntUnaryOperator xAt=i->left+(n==1?plotW/2:(int)Math.round(plotW*(i/(double)(n-1))));
			// x labels (thinned so they don't overlap)
			g.setColor(Color.GRAY);
			int every=Math.max(1,n/12);
			for(int i=0;i<n;i++) {
				if(i%every!=0&&i!=n-1) continue;
				String lab=months.get(i).format(xFmt);
				Rectangle2D b=g.getFontMetrics().getStringBounds(lab,g);
				g.drawString(lab,xAt.applyAsInt(i)-(int)(b.getWidth()/2),top+plotH+16);
			}
			// one line per series; remember point coords for click hit-testing
			ptX=new int[series.size()][n];
			ptY=new int[series.size()][n];
			for(int s=0;s<series.size();s++) {
				boolean sel=(s==selSeries);
				double[] arr=values.get(series.get(s));
				g.setColor(selSeries>=0&&!sel?fade(seriesColor(s)):seriesColor(s));
				g.setStroke(new BasicStroke(sel?(pressing?6f:4f):2f));
				int dot=sel?(pressing?4:3):2;
				int prevX=0,prevY=0;
				for(int i=0;i<n;i++) {
					int x=xAt.applyAsInt(i);
					int y=(int)yAt.applyAsDouble(arr[i]);
					ptX[s][i]=x;
					ptY[s][i]=y;
					if(i>0) g.drawLine(prevX,prevY,x,y);
					g.fillOval(x-dot,y-dot,2*dot,2*dot);
					prevX=x;
					prevY=y;
				}
				if(hasRegression(series.get(s))) {
					double[] trend=regressionEndpoints(arr);
					if(trend!=null) {
						g.setStroke(new BasicStroke(sel?3f:2f,BasicStroke.CAP_BUTT,BasicStroke.JOIN_MITER,10f,new float[] {9f,7f},0f));
						g.drawLine(xAt.applyAsInt(0),(int)yAt.applyAsDouble(trend[0]),xAt.applyAsInt(n-1),
								(int)yAt.applyAsDouble(trend[1]));
					}
				}
			}
			// ring the selected point
			if(selSeries>=0&&selMonth>=0) {
				g.setColor(Color.BLACK);
				g.setStroke(new BasicStroke(2f));
				int x=ptX[selSeries][selMonth],y=ptY[selSeries][selMonth];
				g.drawOval(x-6,y-6,12,12);
			}
			// legend (click a label to highlight its line; click a point to
			// drill in)
			legendHit.clear();
			int lx=left+plotW+14;
			int ly=top+4;
			for(int s=0;s<series.size();s++) {
				boolean sel=(s==selSeries);
				if(sel) { // highlight the selected series' row
					Color c=seriesColor(s);
					g.setColor(new Color(c.getRed(),c.getGreen(),c.getBlue(),55));
					g.fillRoundRect(lx-4,ly-2,right-20,16,6,6);
					g.setColor(c);
					g.setStroke(new BasicStroke(1.5f));
					g.drawRoundRect(lx-4,ly-2,right-20,16,6,6);
				}
				g.setColor(seriesColor(s));
				g.fillRect(lx,ly,12,12);
				g.setColor(sel?Color.BLACK:Color.DARK_GRAY);
				g.setFont(getFont().deriveFont(sel?Font.BOLD:Font.PLAIN,11f));
				g.drawString(series.get(s),lx+18,ly+11);
				legendHit.add(new Rectangle(lx,ly,right-20,16));
				ly+=20;
			}
			g.setFont(getFont().deriveFont(Font.PLAIN,11f));
		}
		private static void drawRightAligned(Graphics2D g,String s,int rightEdge,int y) {
			Rectangle2D b=g.getFontMetrics().getStringBounds(s,g);
			g.drawString(s,Math.max(2,(int)(rightEdge-b.getWidth())),y);
		}
		// ---- fields -------------------------------------------------------
		private final List<String> series; // category names, in legend order
		private final List<YearMonth> months; // x axis, ascending
		private final Map<String,double[]> values; // category -> per-month
													// totals
		private final boolean deviation; // plot value - mean instead of value
		private final java.util.function.Function<Transaction,YearMonth> monthOf;
		private final boolean regressionLines;
		private double max,min; // data range across all series
		private final NumberFormat money=NumberFormat.getCurrencyInstance(Locale.US);
		private final DateTimeFormatter xFmt=DateTimeFormatter.ofPattern("MMM ''yy",Locale.US);
		private final List<Transaction> txns; // retained for point drill-down
		private final Set<String> topSet; // original categories grouped as
											// their own line
		private final boolean hasOther; // whether an "Other" line exists
		private int[][] ptX,ptY; // last-painted point coords [series][month]
		private int selSeries=-1,selMonth=-1; // selected point, -1 = none
		private final List<Rectangle> legendHit=new ArrayList<>(); // legend row
																	// hit boxes
		private boolean pressing; // true while a legend label is held
		private String pane;
		private Set<RemovedSeries> removedSink;
	}
	/** Monthly average and variability for every spending category. */
	/** Background color for a deviation bucket, used across the Std Dev table.
	 * Strong, saturated colors -- pale tints are too subtle to read reliably. */
	private static Color bucketColor(String bucket) {
		return switch(bucket) {
			case "high" -> new Color(255,120,120);
			case "low" -> new Color(120,170,255);
			default -> new Color(180,180,180);
		};
	}
	@SuppressWarnings("serial") static final class StdDevPanel extends JPanel {
		StdDevPanel(List<CategoryDeviation> deviations,Map<String,String> bucketOf) {
			super(new BorderLayout());
			NumberFormat money=NumberFormat.getCurrencyInstance(Locale.US);
			NumberFormat percent=NumberFormat.getPercentInstance(Locale.US);
			percent.setMinimumFractionDigits(1);
			percent.setMaximumFractionDigits(1);
			Object[][] rows=new Object[deviations.size()][7];
			String[] bucketByRow=new String[deviations.size()];
			for(int i=0;i<deviations.size();i++) {
				CategoryDeviation d=deviations.get(i);
				String bucket=bucketOf.getOrDefault(d.category(),"omitted");
				bucketByRow[i]=bucket;
				rows[i][0]=d.category();
				// Numeric columns hold raw Double values, not formatted text, so
				// the row sorter compares them by value instead of alphabetically
				// (which would put $9 after $80). The renderer below formats them
				// for display.
				rows[i][1]=d.average();
				rows[i][2]=d.standardDeviation();
				rows[i][3]=d.maxDeviation();
				rows[i][4]=d.maxSpending();
				rows[i][5]=d.percentage();
				rows[i][6]=bucket.substring(0,1).toUpperCase(Locale.ROOT)+bucket.substring(1);
			}
			DefaultTableModel model=new DefaultTableModel(rows,
					new Object[] {"Category","Monthly Avg","Std Dev","Max Deviation","Max Spending","% of Avg","Status"}) {
				@Override public boolean isCellEditable(int r,int c) {
					return false;
				}
				@Override public Class<?> getColumnClass(int c) {
					return (c>=1&&c<=5)?Double.class:String.class;
				}
			};
			JTable table=new JTable(model);
			table.setAutoCreateRowSorter(true);
			table.setFont(new Font(Font.SANS_SERIF,Font.PLAIN,17));
			table.setRowHeight(28);
			table.getTableHeader().setReorderingAllowed(false);
			table.getTableHeader().setFont(new Font(Font.SANS_SERIF,Font.BOLD,17));
			table.getColumnModel().getColumn(0).setPreferredWidth(250);
			DefaultTableCellRenderer right=new DefaultTableCellRenderer() {
				@Override public Component getTableCellRendererComponent(JTable t,Object v,boolean sel,boolean focus,int row,int col) {
					int modelCol=t.convertColumnIndexToModel(col);
					Object formatted=(v==null)?"":(modelCol==5?percent.format((Double)v):money.format((Double)v));
					Component c=super.getTableCellRendererComponent(t,formatted,sel,focus,row,col);
					c.setBackground(sel?t.getSelectionBackground():bucketColor(bucketByRow[t.convertRowIndexToModel(row)]));
					return c;
				}
			};
			right.setHorizontalAlignment(SwingConstants.RIGHT);
			for(int column=1;column<6;column++)
				table.getColumnModel().getColumn(column).setCellRenderer(right);
			DefaultTableCellRenderer status=new DefaultTableCellRenderer() {
				@Override public Component getTableCellRendererComponent(JTable t,Object v,boolean sel,boolean focus,int row,int col) {
					Component c=super.getTableCellRendererComponent(t,v,sel,focus,row,col);
					c.setBackground(sel?t.getSelectionBackground():bucketColor(bucketByRow[t.convertRowIndexToModel(row)]));
					c.setFont(c.getFont().deriveFont(Font.BOLD));
					return c;
				}
			};
			status.setHorizontalAlignment(SwingConstants.CENTER);
			table.getColumnModel().getColumn(6).setCellRenderer(status);
			table.getColumnModel().getColumn(0).setCellRenderer(new DefaultTableCellRenderer() {
				@Override public Component getTableCellRendererComponent(JTable t,Object v,boolean sel,boolean focus,int row,int col) {
					Component c=super.getTableCellRendererComponent(t,v,sel,focus,row,col);
					c.setBackground(sel?t.getSelectionBackground():bucketColor(bucketByRow[t.convertRowIndexToModel(row)]));
					return c;
				}
			});
			table.getColumnModel().getColumn(1).setPreferredWidth(115);
			table.getColumnModel().getColumn(2).setPreferredWidth(100);
			table.getColumnModel().getColumn(3).setPreferredWidth(125);
			table.getColumnModel().getColumn(4).setPreferredWidth(115);
			table.getColumnModel().getColumn(5).setPreferredWidth(90);
			table.getColumnModel().getColumn(6).setPreferredWidth(90);
			JScrollPane scroll=new JScrollPane(table);
			scroll.setPreferredSize(new Dimension(880,560));
			JPanel center=new JPanel(); // keep the table narrow, don't stretch
										// it
			center.add(scroll);
			add(center,BorderLayout.CENTER);
		}
	}
	// ---- entry point ------------------------------------------------------
	public static void main(String[] args) {
		Options options=parseOptions(args);
		Path csv=options.csv();
		if(csv==null) {
			System.out.println("No file selected.");
			return;
		}
		System.out.println("Category mode: "+(options.mainCategoriesOnly()?"main categories only":"categories and subcategories"));
		System.out.println("Excluded from all spending charts: "+String.join(", ",new TreeSet<>(excludedCategories)));
		System.out.println("CSV rows marked Exclusion=yes are excluded except recognized merchant credits.");
		System.out.println("Final partial month: "+(options.includePartialMonth()?"included":"excluded"));
		if(useDeviationExclusions)
			System.out.println("Excluded only from deviation charts: "+String.join(", ",new TreeSet<>(deviationExcluded)));
		else
			System.out.println("Deviation category exclusions are disabled.");
		System.out.printf(Locale.US,"Omitted: category average below $%,.0f or relative std dev below %.0f%%.%n",omittedMaxAverage,
				deviationMinPercentage*100);
		System.out.printf(Locale.US,"Low (steady): std dev below $%,.0f and max deviation below $%,.0f.%n",deviationMinStddev,highDeviationMinMax);
		System.out.printf(Locale.US,"High deviation means at least $%,.0f std dev, $%,.0f max deviation, or %.0f%% of average.%n",
				highDeviationMinStddev,highDeviationMinMax,highDeviationMinPercentage*100);
		// Load once, unfiltered; each report below filters it for its own
		// purpose.
		List<Transaction> all=loadAllTransactions(csv);
		if(all.isEmpty()) {
			System.out.println("No rows found in "+csv);
			return;
		}
		List<Transaction> detailedSpending=toSpendingTransactions(all,options.includePartialMonth());
		List<Transaction> spending=options.mainCategoriesOnly()?mainCategories(detailedSpending):detailedSpending;
		List<CategoryTotal> totals=categoryTotals(spending);
		List<CategoryDeviation> deviations=categoryMonthlyDeviations(spending);
		List<RecurringCandidate> recurring=findRecurringCandidates(spending);
		totals.forEach(ct->System.out.printf(Locale.US,"%-30s %,12.2f%n",ct.category(),ct.total()));
		SwingUtilities.invokeLater(()->showCharts(csv.getFileName().toString(),all,options));
		List<CheckEntry> checks=findUncategorizedChecks(all);
		printUncategorizedChecks(checks);
		writeUncategorizedChecks(checks,uncategorizedChecksOutput);
		System.out.printf(Locale.US,"Wrote %d uncategorized checks to %s%n",checks.size(),uncategorizedChecksOutput.toAbsolutePath());
		writeRecurringCandidates(recurring,recurringCandidatesOutput);
		System.out.printf(Locale.US,"Wrote %d recurring candidates to %s%n",recurring.size(),recurringCandidatesOutput.toAbsolutePath());
		writeStandardDeviations(deviations,standardDeviationsOutput);
		System.out.printf(Locale.US,"Wrote %d standard deviations to %s%n",deviations.size(),standardDeviationsOutput.toAbsolutePath());
		printUncategorized(all);
	}
	private static Options parseOptions(String[] args) {
		Path csv=null;
		boolean mainCategoriesOnly=false;
		boolean includePartialMonth=true;
		for(String arg:args) {
			if(arg.equals("--main-categories")) {
				mainCategoriesOnly=true;
			} else if(arg.equals("--include-partial-month")) {
				includePartialMonth=true;
			} else if(arg.startsWith("--")) {
				throw new IllegalArgumentException("Unknown option: "+arg+"\nUsage: SpendingPlot [--main-categories] [--include-partial-month] [file.csv]");
			} else if(csv==null) {
				csv=Path.of(arg);
			} else {
				throw new IllegalArgumentException("Usage: SpendingPlot [--main-categories] [--include-partial-month] [file.csv]");
			}
		}
		return new Options(csv==null?chooseOrDefault():csv,mainCategoriesOnly,includePartialMonth);
	}
	// ---- fields -----------------------------------------------------------
	private static final int reversalMaxDays=3;
	private static final Pattern reversalPayee=Pattern.compile("(?i)\\b(adj|adjustment|adjusted|reversal|reversed|refund|credit)\\b");
	private static final Map<String,String> merchantCreditCategories=Map.of("amazon","Shopping","temu","Shopping","walmart","Shopping");
	private static final int defaultChartMonths=12;
	/** Max distinct category lines drawn on the time chart; the rest =
	 * "Other". */
	private static final int maxSeries=100;
	/** Charts/stats include only spending on or after this date; set to null to
	 * include everything. Undated transactions are never dropped by this
	 * filter. */
	private static final LocalDate startDate=LocalDate.of(2025,1,1); // null =
																		// no
																		// filter
	/** Where categories removed from the charts are saved between runs. */
	private static final Path removedCategoriesFile=Path.of("removed-categories.properties");
	/** Deviation panes only: categories whose monthly spending std dev is below
	 * this many dollars are dropped as noise. The survivors are then split at
	 * their median into the High and Low deviation panes. */
	private static final double deviationMinStddev=50;
	/** Minimum standard deviation as a fraction of average monthly spending. */
	private static final double deviationMinPercentage=0.10;
	/** Dollar standard deviation that puts a category in High Deviation. */
	private static final double highDeviationMinStddev=150;
	/** Maximum absolute monthly deviation that puts a category in High Deviation. */
	private static final double highDeviationMinMax=350;
	/** Relative standard deviation that puts a category in High Deviation. */
	private static final double highDeviationMinPercentage=2.0;
	/** Whether names in deviationExcluded are omitted from High and Low. */
	private static final boolean useDeviationExclusions=false;
	/** Categories averaging less than this are omitted outright -- too small
	 * to be worth a deviation chart of either kind. */
	private static final double omittedMaxAverage=25;
	/** Even a small-average category is promoted to High if it ever spiked
	 * past this in a single month. Placeholder value, per Ray, 2026-09-22. */
	private static final double omittedSpikeMax=300;
	/** Deviation pane only: category prefixes dropped when exclusions are on.
	 * A prefix like "Auto & Transport" drops that category and all its
	 * sub-categories. */
	private static final Set<String> deviationExcluded=Set.of("Taxes:Federal Tax","Auto & Transport");
	/** Categories to omit entirely. Account-to-account transfers and card
	 * payments are dropped via the CSV's own "Exclusion" flag; this set only
	 * removes income and Simplifi's generic transfer categories. */
	private static final Set<String> excludedCategories=Set.of("Credit Card Payment","Transfer","Personal Income","Personal Income:Paycheck",
			"Personal Income:Interest Earned");
	/** Where the uncategorized-checks report is written. */
	private static final Path uncategorizedChecksOutput=Path.of("reports","uncategorized-checks.csv");
	/** Where the recurring-payment candidate report is written. */
	private static final Path recurringCandidatesOutput=Path.of("reports","recurring-candidates.csv");
	/** Where the standard-deviation report is written. */
	private static final Path standardDeviationsOutput=Path.of("reports","standard-deviations.csv");
	/** Where exact cross-account duplicate pairs are written before filtering. */
	private static final Path duplicatePairsOutput=Path.of("reports","duplicate-pairs.csv");
	/** Payee pattern for a paper check, e.g. "Check 1234". */
	private static final Pattern checkPayee=Pattern.compile("(?i)^check\\s+(\\d+)\\s*$");
	private static final String[] datePatterns= {"MMM d, yyyy","MMMM d, yyyy", // Simplifi:
																				// "Sep
																				// 12,
																				// 2026"
			"M/d/yyyy","MM/dd/yyyy","M/d/yy","MM/dd/yy","yyyy/M/d","M-d-yyyy","MM-dd-yyyy","d-MMM-yyyy","d MMM yyyy"};
}
