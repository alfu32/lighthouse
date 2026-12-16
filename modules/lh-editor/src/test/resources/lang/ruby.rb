# comment
class A
  attr_reader :x
  def f(y)
    @z = y if y
    puts "hi #{y}"
  end
end
=begin
block
=end
