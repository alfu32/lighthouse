# comment
resource "aws_s3_bucket" "b" {
  bucket = "name-${var.env}"
  count  = 2
  tags = {
    Name = "x"
  }
}
