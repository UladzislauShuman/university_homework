import java.io.PrintWriter

import org.apache.spark.ml.feature.{PCA, StandardScaler, VectorAssembler}
import org.apache.spark.ml.linalg.{Vector => MLVector}
import org.apache.spark.mllib.linalg.{Vectors => OldVectors}
import org.apache.spark.mllib.linalg.distributed.RowMatrix
import org.apache.spark.sql.SparkSession

object DimReduction {

  // выполнить f и вернуть результат вместе со временем выполнения в мс
  def timed[T](f: => T): (T, Long) = {
    val start = System.nanoTime()
    val result = f
    (result, (System.nanoTime() - start) / 1000000)
  }

  def main(args: Array[String]): Unit = {
    val inputPath = args(0)      // csv с датасетом
    val outDir = args(1)         // куда сохранить результаты для графиков
    val repeats = args(2).toInt  // сколько раз повторить каждый замер
    val k = 10                   // сколько компонент считаем

    val spark = SparkSession.builder().appName("DimReduction").getOrCreate()
    spark.sparkContext.setLogLevel("WARN")

    val raw = spark.read
      .option("header", "true")      // первая строка - имена колонок
      .option("inferSchema", "true") // определить типы колонок (тут - числа)
      .csv(inputPath)
    val featureCols = raw.columns.filter(_.startsWith("x")) // x0..x49, без номера кластера

    // 50 отдельных колонок -> одна колонка-вектор features, в таком виде данные принимает spark ml
    val assembler = new VectorAssembler().setInputCols(featureCols).setOutputCol("features")
    val assembled = assembler.transform(raw)
    val selected = assembled.select("features", "cluster")
    // файл небольшой и читается одной частью - делим на 4, чтобы считали оба worker'а
    val data = selected.repartition(4)
    data.cache() // держать в памяти, чтобы каждый замер не перечитывал csv
    println(s"rows=${data.count()} partitions=${data.rdd.getNumPartitions}")

    // ---------- pca ----------
    val pca = new PCA()
      .setInputCol("features")
      .setOutputCol("pca")
      .setK(k)
    val pcaRuns = (1 to repeats).map(_ => timed(pca.fit(data)))
    val pcaModel = pcaRuns.last._1
    val pcaTimes = pcaRuns.map(_._2)

    // pc - матрица 50 x 10, каждый столбец - одна главная компонента
    val pc = pcaModel.pc
    println(s"pca: components ${pc.numRows} x ${pc.numCols}")
    // какую долю общей дисперсии объясняет каждая компонента
    val pcaRatio = pcaModel.explainedVariance.toArray
    println("pca explained variance: " + pcaRatio.map(v => f"$v%.4f").mkString(" "))
    println(f"pca first 10 together: ${pcaRatio.sum}%.4f")

    // проекция: каждая строка 50 чисел -> 10 чисел
    val pcaProjected = pcaModel.transform(data).select("pca", "cluster")
    val pcaRows = pcaProjected.collect()

    // ---------- svd ----------
    // вычитаем из каждого признака его среднее - тогда svd даёт те же направления, что и pca
    val scaler = new StandardScaler()
      .setInputCol("features")
      .setOutputCol("centered")
      .setWithMean(true)  // вычесть среднее
      .setWithStd(false)  // но не делить на стандартное отклонение

    // центрирование + svd - замеряем вместе, в pca вычитание среднего тоже происходит внутри fit
    def runSvd() = {
      val centered = scaler.fit(data).transform(data).select("centered", "cluster")
      // svd в spark есть только в старом api (mllib): RowMatrix - матрица, строки которой разложены по кластеру
      val vectors = centered.rdd.map(r => OldVectors.fromML(r.getAs[MLVector](0))) // строка таблицы -> вектор mllib
      val matrix = new RowMatrix(vectors)
      val svd = matrix.computeSVD(k, computeU = false) // u (10000 x 10) не нужен
      (centered, vectors, svd)
    }
    val svdRuns = (1 to repeats).map(_ => timed(runSvd()))
    val (centered, vectors, svd) = svdRuns.last._1
    val svdTimes = svdRuns.map(_._2)

    // v - матрица 50 x 10, s - 10 сингулярных чисел
    println(s"svd: V ${svd.V.numRows} x ${svd.V.numCols}, singular values: " + svd.s.toArray.map(v => f"$v%.1f").mkString(" "))
    // доля дисперсии компоненты = s^2 / сумма квадратов всех центрированных значений
    val totalSq = vectors.map(v => v.toArray.map(x => x * x).sum).sum()
    val svdRatio = svd.s.toArray.map(s => s * s / totalSq)
    println("svd explained variance: " + svdRatio.map(v => f"$v%.4f").mkString(" "))

    // насколько совпадают направления pca и svd: |косинус| между i-ми компонентами, 1 = одно и то же направление
    val cosines = (0 until k).map { i =>
      val a = (0 until pc.numRows).map(j => pc(j, i))
      val b = (0 until svd.V.numRows).map(j => svd.V(j, i))
      math.abs(a.zip(b).map { case (x, y) => x * y }.sum)
    }
    println("|cos(pca_i, svd_i)|: " + cosines.map(c => f"$c%.4f").mkString(" "))

    // проекция для svd: центрированная строка, умноженная на V
    val vt = svd.V.transpose
    val svdRows = centered.rdd.map(r => (vt.multiply(OldVectors.fromML(r.getAs[MLVector](0))), r.getInt(1))).collect()

    println(s"pca fit ms: ${pcaTimes.mkString(" ")}")
    println(s"svd ms:     ${svdTimes.mkString(" ")}")

    // ---------- сохранить для графиков ----------
    // первые 2 координаты каждой строки + номер кластера
    val pcaOut = new PrintWriter(s"$outDir/spark_pca.csv")
    pcaOut.println("c1,c2,cluster")
    pcaRows.foreach(r => {
      val v = r.getAs[MLVector](0)
      pcaOut.println(s"${v(0)},${v(1)},${r.getInt(1)}")
    })
    pcaOut.close()

    val svdOut = new PrintWriter(s"$outDir/spark_svd.csv")
    svdOut.println("c1,c2,cluster")
    svdRows.foreach { case (v, c) => svdOut.println(s"${v(0)},${v(1)},$c") }
    svdOut.close()

    val ratioOut = new PrintWriter(s"$outDir/spark_explained.csv")
    ratioOut.println("component,pca,svd")
    (0 until k).foreach(i => ratioOut.println(s"${i + 1},${pcaRatio(i)},${svdRatio(i)}"))
    ratioOut.close()

    val timesOut = new PrintWriter(s"$outDir/spark_times.csv")
    timesOut.println("method,ms")
    pcaTimes.foreach(t => timesOut.println(s"pca,$t"))
    svdTimes.foreach(t => timesOut.println(s"svd,$t"))
    timesOut.close()

    spark.stop()
  }
}
